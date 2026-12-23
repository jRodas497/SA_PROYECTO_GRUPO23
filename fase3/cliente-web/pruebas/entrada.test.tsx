import { Code, ConnectError } from "@connectrpc/connect";
import { cleanup, fireEvent, screen } from "@testing-library/react";
import { afterEach, beforeEach, expect, test, vi } from "vitest";
import type { Api } from "../src/api";
import { apiSimulada, sesionSimulada } from "../src/simulado";
import { abrir } from "./apoyo";

const EVENTO = "28034012-fc1d-45dd-b034-1b324758f0dc";

beforeEach(() => {
  localStorage.clear();
  vi.stubGlobal("scrollTo", () => {});
  // jsdom no tiene cámara: la vista debe ofrecer escribir el código
  vi.stubGlobal("navigator", Object.assign(Object.create(navigator), {
    mediaDevices: { getUserMedia: () => Promise.reject(new DOMException("", "NotFoundError")) },
  }));
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

async function comprarBoleto(api: Api): Promise<string> {
  const { reservaId } = await api.inventario.reservarAsiento({ eventoId: EVENTO, asientoId: "palco-0", requestId: "r" });
  const ordenId = (await api.ordenes.crearOrden({ reservaId })).orden?.ordenId ?? "";
  await api.ordenes.consultarOrden({ ordenId });
  return (await api.ordenes.consultarOrden({ ordenId })).orden?.codigoQr ?? "";
}

async function escribir(codigo: string) {
  fireEvent.change(await screen.findByLabelText("Código del boleto"), { target: { value: codigo } });
  fireEvent.click(screen.getByRole("button", { name: "Validar" }));
}

test("el primer escaneo deja entrar con su asiento y el segundo se rechaza", async () => {
  const api = apiSimulada();
  const codigo = await comprarBoleto(api);
  abrir(`#/entrada/${EVENTO}`, api);
  await escribir(codigo);
  expect(await screen.findByText("Puede entrar")).toBeTruthy();
  expect(await screen.findByText("Palco, fila 1, asiento 1")).toBeTruthy();

  fireEvent.click(screen.getByRole("button", { name: "Escanear el siguiente" }));
  await escribir(codigo);
  expect(await screen.findByText("Boleto ya usado")).toBeTruthy();
});

test("reintentar tras una falla de red repite el mismo escaneo_id y no rechaza a quien ya se aceptó", async () => {
  const api = apiSimulada();
  const codigo = await comprarBoleto(api);
  const real = api.boletos.validarBoleto;
  const ids: (string | undefined)[] = [];
  vi.spyOn(api.boletos, "validarBoleto").mockImplementation(async (peticion, opciones) => {
    ids.push(peticion.escaneoId);
    const respuesta = await real(peticion, opciones);
    if (ids.length === 1) throw new ConnectError("se cortó", Code.Unavailable);
    return respuesta;
  });
  abrir(`#/entrada/${EVENTO}`, api);
  await escribir(codigo);
  fireEvent.click(await screen.findByRole("button", { name: "Reintentar" }));

  expect(await screen.findByText("Puede entrar")).toBeTruthy();
  expect(ids[1]).toBe(ids[0]);
});

test.each([
  ["https://ejemplo.com/menu", EVENTO, "Boleto no reconocido"],
  [null, "otro", "Es de otro evento"],
])("un código que no es de este evento se rechaza", async (texto, evento, titulo) => {
  const api = apiSimulada();
  const codigo = texto ?? (await comprarBoleto(api));
  abrir(`#/entrada/${evento}`, api);
  await escribir(codigo);
  expect(await screen.findByText(titulo)).toBeTruthy();
});

test("un comprador no ve la entrada ni escribiendo la dirección", async () => {
  abrir(`#/entrada/${EVENTO}`, apiSimulada(), sesionSimulada(["comprador"]));
  expect(await screen.findByRole("heading", { name: "Eventos" })).toBeTruthy();
  expect(screen.queryByRole("link", { name: "Entrada" })).toBeNull();
});
