// Recorre el cliente web como una persona, con Chrome y pantalla de teléfono. Lo llama ejecutar.sh.
//   flujo.mjs compra    inicio de sesión, compra, QR, entrada, segundo escaneo y permisos
//   flujo.mjs rechazo   la pasarela rechaza el cobro y el asiento vuelve a quedar libre
import { createRequire } from "node:module";
import { writeFileSync } from "node:fs";

const { chromium, devices } = createRequire(new URL("../../cliente-web/package.json", import.meta.url))("playwright-core");
const SITIO = "http://localhost:3000";
const EVENTO = "28034012-fc1d-45dd-b034-1b324758f0dc";
const { CLAVE_USUARIOS, EVIDENCIA, TRABAJO } = process.env;
const errores = [];
const pedidas = [];

function paso(nombre, bien, detalle = "") {
  console.log(`${bien ? "PASA " : "FALLA"}  ${nombre}${detalle ? `: ${detalle}` : ""}`);
}

async function telefono(video) {
  const argumentos = video
    ? ["--use-fake-ui-for-media-stream", "--use-fake-device-for-media-stream", `--use-file-for-fake-video-capture=${video}`] : [];
  const navegador = await chromium.launch({ executablePath: process.env.CHROME || "/usr/bin/google-chrome-stable", args: argumentos });
  const contexto = await navegador.newContext({ ...devices["Pixel 7"], locale: "es-GT",
    permissions: video ? ["camera"] : [] });
  const pagina = await contexto.newPage();
  pagina.setDefaultTimeout(30_000);
  pagina.on("console", (m) => m.type() === "error" && errores.push(m.text()));
  pagina.on("pageerror", (e) => errores.push(String(e)));
  pagina.on("request", (r) => pedidas.push(r));
  return { navegador, pagina };
}

async function entrar(pagina, usuario) {
  await pagina.goto(SITIO);
  await pagina.click("text=Entrar");
  await pagina.waitForURL(/\/realms\/ticketera\/protocol\/openid-connect\/auth/);
  const pedido = new URL(pagina.url()).searchParams;
  await pagina.fill("#username", usuario);
  await pagina.fill("#password", CLAVE_USUARIOS);
  await pagina.click("#kc-login");
  await pagina.waitForSelector("text=Salir");
  return pedido;
}

const foto = (pagina, nombre) => pagina.screenshot({ path: `${EVIDENCIA}/${nombre}.png` });

async function comprar(pagina) {
  await pagina.goto(`${SITIO}/#/evento/${EVENTO}`);
  const asiento = pagina.locator('button[aria-label^="Fila"]:enabled').first();
  const nombre = await asiento.getAttribute("aria-label");
  await asiento.click();
  await pagina.click("text=Reservar");
  await pagina.waitForSelector("text=Confirma tu compra");
  await pagina.click("button:has-text('Pagar')");
  return nombre;
}

/** Convierte lo que se ve en la pantalla del comprador en el video que verá la cámara del personal (Y4M, 640x480). */
async function filmar(pagina, archivo) {
  const imagen = (await pagina.locator(".qr").screenshot()).toString("base64");
  // Se dibuja en una página vacía: la política de seguridad del cliente no deja cargar imágenes data:
  const otra = await pagina.context().newPage();
  const grises = await otra.evaluate(async (base64) => {
    const foto = new Image();
    foto.src = `data:image/png;base64,${base64}`;
    await foto.decode();
    const lienzo = document.createElement("canvas");
    [lienzo.width, lienzo.height] = [640, 480];
    const g = lienzo.getContext("2d");
    g.fillStyle = "#777";
    g.fillRect(0, 0, 640, 480);
    g.drawImage(foto, 130, 50, 380, 380);
    const { data } = g.getImageData(0, 0, 640, 480);
    return Array.from({ length: 640 * 480 }, (_, i) => data[i * 4]);
  }, imagen);
  await otra.close();
  const cuadro = Buffer.concat([Buffer.from("FRAME\n"), Buffer.from(grises), Buffer.alloc(320 * 240 * 2, 128)]);
  writeFileSync(archivo, Buffer.concat([Buffer.from("YUV4MPEG2 W640 H480 F10:1 Ip A1:1 C420jpeg\n"), ...Array(10).fill(cuadro)]));
}

/** Llama a un método sin pasar por la aplicación y devuelve su grpc-status. El token no sale del navegador. */
function llamarDirecto(pagina, metodo, conToken) {
  return pagina.evaluate(async ([ruta, usarToken]) => {
    const guardado = Object.values(sessionStorage).map((v) => { try { return JSON.parse(v); } catch { return {}; } })
      .find((v) => v?.access_token);
    const r = await fetch(ruta, { method: "POST", body: new Uint8Array(5), headers: { "content-type": "application/grpc-web+proto",
      "x-grpc-web": "1", ...(usarToken ? { authorization: `Bearer ${guardado.access_token}` } : {}) } });
    return r.headers.get("grpc-status") ?? /grpc-status:\s*(\d+)/i.exec(await r.text())?.[1] ?? `HTTP ${r.status}`;
  }, [`/ticketera.v1.${metodo}`, conToken]);
}

function revisarPedidas() {
  const conToken = pedidas.filter((r) => /[?&](access_token|refresh_token|id_token)=/.test(r.url()));
  paso("ningún token viaja en una URL", conToken.length === 0);
  const ajenas = new Set(pedidas.map((r) => new URL(r.url())).filter((u) => u.protocol.startsWith("http") && u.hostname !== "localhost")
    .map((u) => u.host));
  paso("la página no llama a terceros", ajenas.size === 0, [...ajenas].join(", "));
  const propios = errores.filter((e) => !/favicon/.test(e));
  paso("sin errores en la consola del navegador (incluye la política de contenido)", propios.length === 0, propios.slice(0, 3).join(" | "));
}

async function compra() {
  const comprador = await telefono();
  const p = comprador.pagina;
  const pedido = await entrar(p, "comprador1");
  paso("inicio de sesión con Authorization Code y PKCE", pedido.get("code_challenge_method") === "S256" && pedido.get("response_type") === "code"
    && !pedido.has("client_secret"), `redirect_uri=${pedido.get("redirect_uri")}`);
  paso("la dirección queda limpia después de entrar", !/[?&](code|state)=/.test(p.url()));
  paso("un comprador no ve la pestaña Entrada", await p.locator("nav >> text=Entrada").count() === 0);

  const asiento = await comprar(p);
  await p.waitForSelector(".qr", { timeout: 60_000 });
  paso("compra completa: reserva, orden, pago y boleto con QR", true, asiento);
  await foto(p, "boleto");
  const llamadas = pedidas.filter((r) => /ReservarAsiento|CrearOrden/.test(r.url())).map((r) => r.headers());
  const trazas = new Set(llamadas.map((h) => h.traceparent?.split("-")[1]));
  paso("la reserva y la orden llevan el mismo id de correlación y la misma traza",
    new Set(llamadas.map((h) => h["x-correlation-id"])).size === 1 && trazas.size === 1 && !trazas.has(undefined));

  await p.goto(`${SITIO}/#/boletos`);
  await p.waitForSelector("text=Concierto");
  paso("el boleto sigue en Mis boletos", true);
  paso("validar un boleto como comprador", await llamarDirecto(p, "BoletosService/ValidarBoleto", true) === "7", "PERMISSION_DENIED");
  paso("validar un boleto sin sesión", await llamarDirecto(p, "BoletosService/ValidarBoleto", false) === "16", "UNAUTHENTICATED");

  await p.goBack();
  await p.waitForSelector(".qr");
  await filmar(p, `${TRABAJO}/camara.y4m`);
  const personal = await telefono(`${TRABAJO}/camara.y4m`);
  const q = personal.pagina;
  await entrar(q, "organizador1");
  await q.click("nav >> text=Entrada");
  await q.click("text=Concierto");
  await q.waitForSelector(".veredicto");
  paso("la cámara lee el QR y el boleto entra", await q.locator(".veredicto h1").innerText() === "Puede entrar",
    (await q.locator(".veredicto").innerText()).split("\n").filter(Boolean).slice(0, 2).join(", "));
  await foto(q, "entrada-aceptada");
  await q.click("text=Escanear el siguiente");
  await q.waitForSelector(".veredicto");
  paso("el segundo escaneo se rechaza", await q.locator(".veredicto h1").innerText() === "Boleto ya usado");
  await foto(q, "entrada-rechazada");

  await p.click("text=Salir");
  await p.waitForSelector("text=Entrar");
  paso("al salir no queda ningún token en la pestaña", await p.evaluate(() => !JSON.stringify(sessionStorage).includes("access_token")));
  revisarPedidas();
  await personal.navegador.close();
  await comprador.navegador.close();
}

async function rechazo() {
  const { navegador, pagina } = await telefono();
  await entrar(pagina, "comprador1");
  const asiento = await comprar(pagina);
  await pagina.waitForSelector("text=El pago fue rechazado", { timeout: 60_000 });
  paso("con el pago rechazado se explica qué pasó y no hay boleto", await pagina.locator(".qr").count() === 0, asiento);
  await foto(pagina, "pago-rechazado");
  await pagina.goto(`${SITIO}/#/evento/${EVENTO}`);
  const boton = pagina.locator(`button[aria-label^="${asiento}"]`).first();
  let libre = false;
  for (let i = 0; i < 20 && !libre; i++) {
    await pagina.reload();
    await boton.waitFor();
    libre = await boton.isEnabled();
  }
  paso("la Saga compensó: el asiento volvió a quedar libre", libre, asiento);
  await navegador.close();
}

try {
  await (process.argv[2] === "rechazo" ? rechazo : compra)();
} catch (e) {
  paso(process.argv[2], false, String(e.message ?? e).split("\n")[0]);
  process.exitCode = 1;
}
