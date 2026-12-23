import { Code, ConnectError } from "@connectrpc/connect";
import { cleanup, fireEvent, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { CORRELACION } from "../src/api";
import { EstadoOrden } from "../src/gen/ordenes_pb";
import { comprasDe } from "../src/guardado";
import { apiSimulada, sesionSimulada } from "../src/simulado";
import { abrir } from "./apoyo";

const EVENTO = "28034012-fc1d-45dd-b034-1b324758f0dc";

beforeEach(() => {
  localStorage.clear();
  vi.stubGlobal("scrollTo", () => {});
});
afterEach(cleanup);

async function reservar(api = apiSimulada()) {
  const vista = abrir(`#/evento/${EVENTO}`, api);
  fireEvent.click(await screen.findByLabelText("Fila 1, asiento 1"));
  fireEvent.click(screen.getByRole("button", { name: "Reservar" }));
  await screen.findByText("Confirma tu compra");
  return vista;
}

test("de elegir asiento a recibir el boleto con su QR, sin guardar el QR en el teléfono", async () => {
  await reservar();
  fireEvent.click(screen.getByRole("button", { name: /^Pagar/ }));

  expect(await screen.findByLabelText("Código QR del boleto", {}, { timeout: 5000 })).toBeTruthy();
  expect(screen.getByText("Palco, fila 1, asiento 1")).toBeTruthy();
  expect(comprasDe("simulado")[0]?.ordenId).toBeTruthy();
  expect(JSON.stringify(localStorage)).not.toContain("TKT1");
});

test.each([
  [EstadoOrden.RECHAZADA, "El pago fue rechazado"],
  [EstadoOrden.EXPIRADA, "Tu reserva venció"],
  [EstadoOrden.COMPENSADA, "Devolvimos tu pago"],
])("una Saga que termina en %s explica qué pasó y no muestra boleto", async (resultado, titulo) => {
  await reservar(apiSimulada({ resultado }));
  fireEvent.click(screen.getByRole("button", { name: /^Pagar/ }));

  expect(await screen.findByText(titulo, {}, { timeout: 5000 })).toBeTruthy();
  expect(screen.queryByLabelText("Código QR del boleto")).toBeNull();
});

test("si la respuesta de la reserva se pierde, reintentar usa el mismo request_id y la misma traza", async () => {
  const api = apiSimulada();
  const real = api.inventario.reservarAsiento;
  const pedidos: { requestId?: string; correlacion: string | null; traza?: string }[] = [];
  vi.spyOn(api.inventario, "reservarAsiento").mockImplementation(async (peticion, opciones) => {
    const cabeceras = new Headers(opciones?.headers);
    pedidos.push({
      requestId: peticion.requestId, correlacion: cabeceras.get(CORRELACION), traza: cabeceras.get("traceparent")?.split("-")[1],
    });
    const respuesta = await real(peticion, opciones);
    if (pedidos.length === 1) throw new ConnectError("se cortó", Code.Unavailable);
    return respuesta;
  });
  abrir(`#/evento/${EVENTO}`, api);
  fireEvent.click(await screen.findByLabelText("Fila 1, asiento 2"));
  fireEvent.click(screen.getByRole("button", { name: "Reservar" }));
  await screen.findByText(/no responde en este momento/);
  fireEvent.click(screen.getByRole("button", { name: "Reservar" }));

  await screen.findByText("Confirma tu compra");
  expect(pedidos).toHaveLength(2);
  expect(pedidos[1]).toEqual(pedidos[0]);
  expect(pedidos[0]?.traza).toMatch(/^[0-9a-f]{32}$/);
});

test("un asiento que otra persona tomó se avisa y se actualiza el mapa", async () => {
  const api = apiSimulada();
  abrir(`#/evento/${EVENTO}`, api);
  fireEvent.click(await screen.findByLabelText("Fila 1, asiento 1"));
  await api.inventario.reservarAsiento({ eventoId: EVENTO, asientoId: "palco-0", requestId: "otra-persona" });
  fireEvent.click(screen.getByRole("button", { name: "Reservar" }));

  expect(await screen.findByText(/Alguien tomó ese asiento/)).toBeTruthy();
  await waitFor(() => expect(screen.getByLabelText<HTMLButtonElement>("Fila 1, asiento 1, ocupado").disabled).toBe(true));
});

test("una reserva vencida no se puede pagar y ofrece elegir otra vez", async () => {
  await reservar(apiSimulada({ vigenciaMs: -1 }));
  expect(screen.getByText(/Se acabó el tiempo de tu reserva/)).toBeTruthy();
  expect(screen.queryByRole("button", { name: /^Pagar/ })).toBeNull();
});

test("al volver a abrir la página, la compra pagada sigue en Mis boletos", async () => {
  const api = apiSimulada();
  const vista = await reservar(api);
  fireEvent.click(screen.getByRole("button", { name: /^Pagar/ }));
  await screen.findByLabelText("Código QR del boleto", {}, { timeout: 5000 });
  vista.unmount();

  abrir("#/boletos", api);
  fireEvent.click(screen.getByText("Concierto de Apertura"));
  expect(await screen.findByLabelText("Código QR del boleto", {}, { timeout: 5000 })).toBeTruthy();
});

test("quien no es comprador ve los asientos pero no puede reservar", async () => {
  abrir(`#/evento/${EVENTO}`, apiSimulada(), sesionSimulada(["organizador-staff"]));
  fireEvent.click(await screen.findByLabelText("Fila 1, asiento 1"));
  expect(screen.queryByRole("button", { name: "Reservar" })).toBeNull();
  expect(screen.getByText(/no comprar/)).toBeTruthy();
});
