import type { Compra } from "./compra";

/**
 * Compras de cada usuario en este teléfono. El contrato no tiene un método que liste las órdenes de un comprador, así
 * que se guarda el id de cada orden y el boleto se vuelve a pedir al servidor. El código QR nunca se guarda: es la
 * credencial de entrada.
 */
const clave = (usuarioId: string) => `ticketera.compras.${usuarioId}`;
const MAXIMO = 50;

export function comprasDe(usuarioId: string): Compra[] {
  try {
    const guardadas: unknown = JSON.parse(localStorage.getItem(clave(usuarioId)) ?? "[]");
    return Array.isArray(guardadas) ? (guardadas as Compra[]).filter((c) => typeof c?.reservaId === "string") : [];
  } catch {
    return [];
  }
}

export function guardarCompra(usuarioId: string, compra: Compra): void {
  const otras = comprasDe(usuarioId).filter((c) => c.reservaId !== compra.reservaId);
  localStorage.setItem(clave(usuarioId), JSON.stringify([compra, ...otras].slice(0, MAXIMO)));
}

export function olvidarCompra(usuarioId: string, reservaId: string): void {
  localStorage.setItem(clave(usuarioId), JSON.stringify(comprasDe(usuarioId).filter((c) => c.reservaId !== reservaId)));
}
