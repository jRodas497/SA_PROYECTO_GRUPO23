import { Code, ConnectError, createRouterTransport } from "@connectrpc/connect";
import { expect, test, vi } from "vitest";
import { conCorrelacion, conToken, CORRELACION, crearApi } from "../src/api";
import { nuevoFlujo, type Compra, seguirOrden } from "../src/compra";
import { mensajeDe, razonDe } from "../src/errores";
import { CatalogoService } from "../src/gen/catalogo_pb";
import { ErrorInfoSchema } from "../src/gen/google/rpc/error_info_pb";
import { EstadoOrden } from "../src/gen/ordenes_pb";
import { rolesDe, type Sesion } from "../src/sesion";
import { apiSimulada, sesionSimulada } from "../src/simulado";

function servidor(sesion: Sesion, vigente: string) {
  const vistos: { autorizacion: string | null; correlacion: string | null }[] = [];
  const api = crearApi(createRouterTransport(({ service }) => {
    service(CatalogoService, {
      listarEventos(_, contexto) {
        const autorizacion = contexto.requestHeader.get("authorization");
        vistos.push({ autorizacion, correlacion: contexto.requestHeader.get(CORRELACION) });
        if (autorizacion !== `Bearer ${vigente}`) throw new ConnectError("no", Code.Unauthenticated);
        return { eventos: [] };
      },
    });
  }, { transport: { interceptors: [conCorrelacion, conToken(sesion)] } }));
  return { api, vistos };
}

test("un token rechazado se renueva y la llamada se repite una sola vez, con la misma correlación", async () => {
  const sesion: Sesion = { ...sesionSimulada(), token: async () => "viejo", renovar: vi.fn(async () => "nuevo") };
  const { api, vistos } = servidor(sesion, "nuevo");
  await api.catalogo.listarEventos({});
  expect(vistos.map((v) => v.autorizacion)).toEqual(["Bearer viejo", "Bearer nuevo"]);
  expect(vistos[0]?.correlacion).toMatch(/^[0-9a-f-]{36}$/);
  expect(vistos[1]?.correlacion).toBe(vistos[0]?.correlacion);
});

test("si la renovación tampoco sirve, no entra en un ciclo", async () => {
  const sesion: Sesion = { ...sesionSimulada(), token: async () => "viejo", renovar: async () => "otro-malo" };
  const { api, vistos } = servidor(sesion, "nunca");
  await expect(api.catalogo.listarEventos({})).rejects.toMatchObject({ code: Code.Unauthenticated });
  expect(vistos).toHaveLength(2);
});

test("sin sesión no se llama al servidor", async () => {
  const { api, vistos } = servidor({ ...sesionSimulada(), token: async () => null }, "x");
  await expect(api.catalogo.listarEventos({})).rejects.toMatchObject({ code: Code.Unauthenticated });
  expect(vistos).toHaveLength(0);
});

test("los errores se explican por su reason y nunca muestran el texto del servidor", () => {
  const falla = new ConnectError("Connection to 10.0.0.5 refused", Code.FailedPrecondition, undefined, [
    { desc: ErrorInfoSchema, value: { reason: "ASIENTO_NO_DISPONIBLE", domain: "ticketera.v1" } },
  ]);
  expect(razonDe(falla)).toBe("ASIENTO_NO_DISPONIBLE");
  expect(mensajeDe(falla)).toMatch(/Alguien tomó ese asiento/);
  expect(mensajeDe(new ConnectError("Connection to 10.0.0.5 refused", Code.Internal))).not.toContain("10.0.0.5");
  expect(mensajeDe(new ConnectError("x", Code.Unavailable))).toMatch(/no responde/);
  expect(mensajeDe(ConnectError.from(new TypeError("Failed to fetch")))).toMatch(/No hay conexión/);
});

test("seguir la orden tolera una consulta fallida y se rinde sin inventar un resultado", async () => {
  const api = apiSimulada();
  const { reservaId } = await api.inventario.reservarAsiento({ asientoId: "palco-0", requestId: "r" });
  const ordenId = (await api.ordenes.crearOrden({ reservaId })).orden?.ordenId;
  const compra = { reservaId, ordenId, ...nuevoFlujo() } as Compra;
  const real = api.ordenes.consultarOrden;
  let fallas = 1;
  vi.spyOn(api.ordenes, "consultarOrden").mockImplementation((p, o) =>
    fallas-- > 0 ? Promise.reject(new ConnectError("x", Code.Unavailable)) : real(p, o));
  const senal = new AbortController().signal;
  expect((await seguirOrden(api, compra, senal, { esperaMs: 1 }))?.estado).toBe(EstadoOrden.COMPLETADA);

  vi.spyOn(api.ordenes, "consultarOrden").mockResolvedValue({ orden: { estado: EstadoOrden.EN_PROCESO } } as never);
  expect(await seguirOrden(api, compra, senal, { esperaMs: 1, plazoMs: 15 })).toBeNull();
});

test("los roles salen de realm_access y un token ilegible no da ninguno", () => {
  const cuerpo = btoa(JSON.stringify({ realm_access: { roles: ["comprador", 7] } })).replace(/=+$/, "");
  expect([...rolesDe(`a.${cuerpo}.c`)]).toEqual(["comprador"]);
  expect(rolesDe("basura").size).toBe(0);
});
