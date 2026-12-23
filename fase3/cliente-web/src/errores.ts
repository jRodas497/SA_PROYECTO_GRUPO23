import { Code, ConnectError } from "@connectrpc/connect";
import { ErrorInfoSchema } from "./gen/google/rpc/error_info_pb";

/** Mensajes por `reason`, que es lo estable del contrato (fase2/proto/README.md); el texto del servidor no se muestra */
const POR_RAZON: Record<string, string> = {
  ASIENTO_NO_DISPONIBLE: "Alguien tomó ese asiento antes. Elige otro.",
  RESERVA_NO_VIGENTE: "Se acabó el tiempo de tu reserva. Elige el asiento otra vez.",
  NO_ENCONTRADO: "No encontramos lo que buscas.",
  INVENTARIO_NO_DISPONIBLE: "No pudimos confirmar tu reserva en este momento. Vuelve a intentarlo.",
  MONOLITO_SATURADO: "Hay mucha gente comprando. Espera unos segundos y vuelve a intentarlo.",
  INVENTARIO_SATURADO: "Hay mucha gente comprando. Espera unos segundos y vuelve a intentarlo.",
  PERMISO_DENEGADO: "Tu cuenta no tiene permiso para hacer esto.",
  TOKEN_INVALIDO: "Tu sesión terminó. Vuelve a entrar.",
};

const POR_CODIGO: Partial<Record<Code, string>> = {
  [Code.Unauthenticated]: "Tu sesión terminó. Vuelve a entrar.",
  [Code.PermissionDenied]: "Tu cuenta no tiene permiso para hacer esto.",
  [Code.ResourceExhausted]: "Hay mucha gente comprando. Espera unos segundos y vuelve a intentarlo.",
  [Code.DeadlineExceeded]: "El servicio tardó demasiado. Vuelve a intentarlo.",
  [Code.Unavailable]: "El servicio no responde en este momento. Vuelve a intentarlo.",
};

export function razonDe(falla: unknown): string {
  return ConnectError.from(falla).findDetails(ErrorInfoSchema).find((d) => d.domain === "ticketera.v1")?.reason ?? "";
}

export function mensajeDe(falla: unknown): string {
  const error = ConnectError.from(falla);
  // fetch falla con TypeError cuando no hay red; Connect lo envuelve con el código Unknown
  if (error.cause instanceof TypeError || falla instanceof TypeError) {
    return "No hay conexión. Revisa tu internet y vuelve a intentarlo.";
  }
  return POR_RAZON[razonDe(falla)] ?? POR_CODIGO[error.code] ?? "Algo falló de nuestro lado. Vuelve a intentarlo.";
}

export function esSesionTerminada(falla: unknown): boolean {
  return ConnectError.from(falla).code === Code.Unauthenticated;
}
