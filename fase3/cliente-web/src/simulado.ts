import { create } from "@bufbuild/protobuf";
import { timestampFromMs } from "@bufbuild/protobuf/wkt";
import { Code, ConnectError, createRouterTransport } from "@connectrpc/connect";
import { type Api, crearApi } from "./api";
import { BoletosService, ResultadoValidacion } from "./gen/boletos_pb";
import { CatalogoService } from "./gen/catalogo_pb";
import { EstadoAsiento, EstadoReserva } from "./gen/comun_pb";
import { ErrorInfoSchema } from "./gen/google/rpc/error_info_pb";
import { type Asiento, AsientoSchema, InventarioService } from "./gen/inventario_pb";
import { EstadoOrden, type Orden, OrdenesService, OrdenSchema } from "./gen/ordenes_pb";
import { ROL_COMPRADOR, ROL_PERSONAL, type Sesion } from "./sesion";

/**
 * Servicios simulados con los mismos contratos, para desarrollar y probar sin backend. No reemplazan la evidencia real:
 * aquí no hay Saga, Kafka, PostgreSQL ni seguridad.
 */
export function apiSimulada({ resultado = EstadoOrden.COMPLETADA, vigenciaMs = 600_000 } = {}): Api {
  const EVENTO = "28034012-fc1d-45dd-b034-1b324758f0dc";
  const zonas = [
    { zonaId: "palco", nombre: "Palco", precio: { moneda: "GTQ", centavos: 80_000n } },
    { zonaId: "general", nombre: "General", precio: { moneda: "GTQ", centavos: 12_000n } },
  ];
  const eventos = [
    { eventoId: EVENTO, nombre: "Concierto de Apertura", lugar: "Estadio Central", fecha: timestampFromMs(Date.UTC(2027, 1, 14, 2)), zonas },
    { eventoId: "otro", nombre: "Clásico Nacional", lugar: "Estadio Central", fecha: timestampFromMs(Date.UTC(2027, 2, 20, 23)), zonas },
  ];
  const asientos: Asiento[] = zonas.flatMap((z) =>
    Array.from({ length: 24 }, (_, i) =>
      create(AsientoSchema, {
        asientoId: `${z.zonaId}-${i}`, zonaId: z.zonaId, fila: String(Math.floor(i / 12) + 1), numero: (i % 12) + 1,
        estado: i % 5 === 3 ? EstadoAsiento.VENDIDO : EstadoAsiento.DISPONIBLE,
      })));
  const reservas = new Map<string, { reservaId: string; asiento: Asiento }>();
  const ordenes = new Map<string, Orden>();
  const usados = new Map<string, { escaneoId: string; en: number }>();
  const error = (codigo: Code, reason: string) =>
    new ConnectError(reason, codigo, undefined, [{ desc: ErrorInfoSchema, value: { reason, domain: "ticketera.v1" } }]);

  return crearApi(createRouterTransport(({ service }) => {
    service(CatalogoService, { listarEventos: () => ({ eventos }) });
    service(InventarioService, {
      obtenerDisponibilidad: () => ({ asientos }),
      reservarAsiento({ asientoId, requestId }) {
        let reserva = reservas.get(requestId);
        if (!reserva) {
          const asiento = asientos.find((a) => a.asientoId === asientoId);
          if (!asiento) throw error(Code.NotFound, "NO_ENCONTRADO");
          if (asiento.estado !== EstadoAsiento.DISPONIBLE) throw error(Code.FailedPrecondition, "ASIENTO_NO_DISPONIBLE");
          asiento.estado = EstadoAsiento.RESERVADO;
          reserva = { reservaId: crypto.randomUUID(), asiento };
          reservas.set(requestId, reserva);
        }
        return { reservaId: reserva.reservaId, estado: EstadoReserva.ACTIVA, expiresAt: timestampFromMs(Date.now() + vigenciaMs) };
      },
    });
    service(OrdenesService, {
      crearOrden({ reservaId }) {
        const reserva = [...reservas.values()].find((r) => r.reservaId === reservaId);
        if (!reserva) throw error(Code.FailedPrecondition, "RESERVA_NO_VIGENTE");
        const previa = [...ordenes.values()].find((o) => o.reservaId === reservaId);
        const orden = previa ?? create(OrdenSchema, {
          ordenId: crypto.randomUUID(), reservaId, eventoId: EVENTO, asientoId: reserva.asiento.asientoId,
          estado: EstadoOrden.PENDIENTE_PAGO, total: { moneda: "GTQ", centavos: 80_000n },
        });
        ordenes.set(orden.ordenId, orden);
        return { orden };
      },
      consultarOrden({ ordenId }) {
        const orden = ordenes.get(ordenId);
        if (!orden) throw error(Code.NotFound, "NO_ENCONTRADO");
        // Avanza un paso por consulta, como la Saga: pendiente, en proceso y estado final
        if (orden.estado === EstadoOrden.PENDIENTE_PAGO) orden.estado = EstadoOrden.EN_PROCESO;
        else if (orden.estado === EstadoOrden.EN_PROCESO) {
          orden.estado = resultado;
          if (resultado === EstadoOrden.COMPLETADA) {
            orden.boletoId = crypto.randomUUID();
            orden.codigoQr = `TKT1.${orden.boletoId}.simulado-simulado-simulado`;
          }
        }
        return { orden };
      },
    });
    service(BoletosService, {
      validarBoleto({ codigoQr, eventoId, escaneoId }) {
        const orden = [...ordenes.values()].find((o) => o.codigoQr === codigoQr);
        if (!orden) return { resultado: ResultadoValidacion.NO_RECONOCIDO };
        if (orden.eventoId !== eventoId) return { resultado: ResultadoValidacion.OTRO_EVENTO };
        const uso = usados.get(codigoQr) ?? { escaneoId, en: Date.now() };
        usados.set(codigoQr, uso);
        return {
          resultado: uso.escaneoId === escaneoId ? ResultadoValidacion.ACEPTADO : ResultadoValidacion.YA_USADO,
          boletoId: orden.boletoId, asientoId: orden.asientoId, usadoEn: timestampFromMs(uso.en),
        };
      },
    });
  }));
}

export function sesionSimulada(roles = [ROL_COMPRADOR, ROL_PERSONAL]): Sesion {
  return {
    usuario: () => ({ id: "simulado", nombre: "Persona simulada", roles: new Set(roles) }),
    token: async () => "simulado",
    renovar: async () => "simulado",
    entrar: async () => {},
    salir: async () => {},
  };
}
