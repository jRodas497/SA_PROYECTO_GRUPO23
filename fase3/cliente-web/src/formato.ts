import { type Timestamp, timestampDate } from "@bufbuild/protobuf/wkt";
import type { Asiento } from "./gen/inventario_pb";

export function dinero(centavos: number | bigint, moneda: string): string {
  return new Intl.NumberFormat("es-GT", { style: "currency", currency: moneda || "GTQ" }).format(Number(centavos) / 100);
}

// La hora del evento es la del lugar, no la del teléfono
const ZONA = "America/Guatemala";

export function fecha(marca?: Timestamp): string {
  if (!marca) return "";
  return new Intl.DateTimeFormat("es-GT", {
    weekday: "long", day: "numeric", month: "long", year: "numeric", hour: "numeric", minute: "2-digit", timeZone: ZONA,
  }).format(timestampDate(marca));
}

export function hora(marca?: Timestamp): string {
  if (!marca) return "";
  return new Intl.DateTimeFormat("es-GT", {
    day: "numeric", month: "short", hour: "numeric", minute: "2-digit", second: "2-digit", timeZone: ZONA,
  }).format(timestampDate(marca));
}

export function nombreDeAsiento(asiento: Asiento, zona: string): string {
  return `${zona}, fila ${asiento.fila}, asiento ${asiento.numero}`;
}
