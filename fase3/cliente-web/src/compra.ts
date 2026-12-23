import type { CallOptions } from "@connectrpc/connect";
import { type Api, CORRELACION } from "./api";
import { EstadoOrden, type Orden } from "./gen/ordenes_pb";

/** Compra en curso. Se guarda en el teléfono al reservar, para seguirla aunque el navegador cierre la página */
export interface Compra {
  reservaId: string;
  venceEn: number;
  eventoId: string;
  evento: string;
  asiento: string;
  centavos: number;
  moneda: string;
  /** Hace idempotente a CrearOrden: repetir el pago de la misma reserva nunca crea otra orden */
  claveIdempotencia: string;
  /** Un solo id para la reserva, la orden y las consultas: con él se encuentra toda la compra en Loki */
  correlacion: string;
  /** Un solo trace_id W3C para la reserva y la orden, que la Saga continúa por gRPC y Kafka */
  traza: string;
  ordenId?: string;
}

export const ESTADOS_FINALES: ReadonlySet<EstadoOrden> = new Set([
  EstadoOrden.COMPLETADA,
  EstadoOrden.RECHAZADA,
  EstadoOrden.EXPIRADA,
  EstadoOrden.COMPENSADA,
]);

function hexadecimal(bytes: number): string {
  return Array.from(crypto.getRandomValues(new Uint8Array(bytes)), (b) => b.toString(16).padStart(2, "0")).join("");
}

export function nuevoFlujo(): Pick<Compra, "correlacion" | "traza"> {
  return { correlacion: crypto.randomUUID(), traza: hexadecimal(16) };
}

/** Cabeceras de los pasos de una compra. Las consultas repetidas no llevan traza: la llenarían de ruido */
export function opciones(flujo: Pick<Compra, "correlacion" | "traza">, trazar = true, signal?: AbortSignal): CallOptions {
  const headers: Record<string, string> = { [CORRELACION]: flujo.correlacion };
  if (trazar) headers.traceparent = `00-${flujo.traza}-${hexadecimal(8)}-01`;
  return { headers, signal };
}

export async function pagar(api: Api, compra: Compra): Promise<Orden> {
  const { orden } = await api.ordenes.crearOrden(
    { reservaId: compra.reservaId, claveIdempotencia: compra.claveIdempotencia },
    opciones(compra),
  );
  if (!orden) throw new Error("CrearOrden respondió sin orden");
  return orden;
}

/**
 * Consulta la orden hasta que la Saga termina. Tolera fallas pasajeras de una consulta, porque la compra sigue en el
 * servidor; devuelve null si se acaba la espera con la orden todavía en curso.
 */
export async function seguirOrden(
  api: Api,
  compra: Compra,
  signal: AbortSignal,
  { esperaMs = 1000, plazoMs = 45_000 } = {},
): Promise<Orden | null> {
  if (!compra.ordenId) throw new Error("la compra no tiene orden");
  const limite = Date.now() + plazoMs;
  let ultimaFalla: unknown;
  while (Date.now() < limite) {
    signal.throwIfAborted();
    try {
      const { orden } = await api.ordenes.consultarOrden({ ordenId: compra.ordenId }, opciones(compra, false, signal));
      ultimaFalla = undefined;
      if (orden && ESTADOS_FINALES.has(orden.estado)) return orden;
    } catch (falla) {
      signal.throwIfAborted();
      ultimaFalla = falla;
    }
    await new Promise((listo) => setTimeout(listo, esperaMs));
  }
  if (ultimaFalla) throw ultimaFalla;
  return null;
}
