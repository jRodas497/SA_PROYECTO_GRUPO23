import { timestampMs } from "@bufbuild/protobuf/wkt";
import { useRef, useState } from "react";
import { nuevoFlujo, opciones } from "../compra";
import { Cargando, Falla, useAplicacion, useCarga } from "../contexto";
import { razonDe } from "../errores";
import { dinero, fecha, nombreDeAsiento } from "../formato";
import { EstadoAsiento } from "../gen/comun_pb";
import type { Asiento } from "../gen/inventario_pb";
import { guardarCompra } from "../guardado";
import { ROL_COMPRADOR } from "../sesion";

export function Evento({ eventoId }: { eventoId: string }) {
  const { api, usuario } = useAplicacion();
  const carga = useCarga(eventoId, async (signal) => {
    const [catalogo, disponibilidad] = await Promise.all([
      api.catalogo.listarEventos({}, { signal }),
      api.inventario.obtenerDisponibilidad({ eventoId }, { signal }),
    ]);
    return { evento: catalogo.eventos.find((e) => e.eventoId === eventoId), asientos: disponibilidad.asientos };
  });
  const [zonaElegida, setZona] = useState<string>();
  const [elegido, setElegido] = useState<Asiento>();
  const [reservando, setReservando] = useState(false);
  const [falla, setFalla] = useState<unknown>();
  // El mismo intento conserva su request_id: si la respuesta se perdió, repetir devuelve la misma reserva
  const intento = useRef<{ asientoId: string; requestId: string } & ReturnType<typeof nuevoFlujo>>(undefined);

  if (!carga.datos) return carga.falla !== undefined ? <Falla falla={carga.falla} reintentar={carga.recargar} /> : <Cargando />;
  const { evento, asientos } = carga.datos;
  if (!evento) return <p>Este evento ya no está a la venta. <a href="#/">Ver eventos</a></p>;

  const zona = evento.zonas.find((z) => z.zonaId === zonaElegida) ?? evento.zonas[0];
  const deLaZona = asientos.filter((a) => a.zonaId === zona?.zonaId);
  const filas = new Map<string, Asiento[]>();
  for (const a of deLaZona) filas.set(a.fila, [...(filas.get(a.fila) ?? []), a]);
  const puedeComprar = usuario.roles.has(ROL_COMPRADOR);

  async function reservar(asiento: Asiento) {
    if (!evento || !zona?.precio) return;
    if (intento.current?.asientoId !== asiento.asientoId) {
      intento.current = { asientoId: asiento.asientoId, requestId: crypto.randomUUID(), ...nuevoFlujo() };
    }
    const { requestId, correlacion, traza } = intento.current;
    setReservando(true);
    setFalla(undefined);
    try {
      const reserva = await api.inventario.reservarAsiento(
        { eventoId, asientoId: asiento.asientoId, requestId }, opciones({ correlacion, traza }));
      guardarCompra(usuario.id, {
        reservaId: reserva.reservaId,
        venceEn: reserva.expiresAt ? timestampMs(reserva.expiresAt) : Date.now(),
        eventoId,
        evento: evento.nombre,
        asiento: nombreDeAsiento(asiento, zona.nombre),
        centavos: Number(zona.precio.centavos),
        moneda: zona.precio.moneda,
        claveIdempotencia: crypto.randomUUID(),
        correlacion,
        traza,
      });
      location.hash = `#/compra/${reserva.reservaId}`;
    } catch (error) {
      setFalla(error);
      if (razonDe(error) === "ASIENTO_NO_DISPONIBLE") {
        intento.current = undefined;
        setElegido(undefined);
        carga.recargar();
      }
    } finally {
      setReservando(false);
    }
  }

  return (
    <>
      <h1>{evento.nombre}</h1>
      <p className="detalle">{fecha(evento.fecha)}<br />{evento.lugar}</p>
      <div className="zonas" role="group" aria-label="Zona">
        {evento.zonas.map((z) => (
          <button key={z.zonaId} type="button" aria-pressed={z === zona}
            onClick={() => { setZona(z.zonaId); setElegido(undefined); }}>
            {z.nombre}
            {z.precio && <small>{dinero(z.precio.centavos, z.precio.moneda)}</small>}
          </button>
        ))}
      </div>
      {deLaZona.length === 0 && <p>Esta zona todavía no tiene asientos a la venta.</p>}
      <div className="mapa">
        {[...filas].sort(([a], [b]) => a.localeCompare(b, "es", { numeric: true })).map(([fila, lugares]) => (
          <div className="fila" key={fila} role="group" aria-label={`Fila ${fila}`}>
            <span className="fila-nombre">{fila}</span>
            {[...lugares].sort((a, b) => a.numero - b.numero).map((a) => (
              <button key={a.asientoId} type="button" className="asiento"
                disabled={a.estado !== EstadoAsiento.DISPONIBLE}
                aria-pressed={a.asientoId === elegido?.asientoId}
                aria-label={`Fila ${a.fila}, asiento ${a.numero}${a.estado === EstadoAsiento.DISPONIBLE ? "" : ", ocupado"}`}
                onClick={() => { setElegido(a); setFalla(undefined); }}>
                {a.numero}
              </button>
            ))}
          </div>
        ))}
      </div>
      <p className="leyenda"><i className="libre" /> Libre <i className="tomado" /> Ocupado <i className="mio" /> Tu elección</p>
      {falla !== undefined && <Falla falla={falla} />}
      {!puedeComprar && <p className="aviso">Tu cuenta puede consultar asientos, pero no comprar.</p>}
      {elegido && zona?.precio && puedeComprar && (
        <div className="barra">
          <span>{nombreDeAsiento(elegido, zona.nombre)}<br /><b>{dinero(zona.precio.centavos, zona.precio.moneda)}</b></span>
          <button type="button" className="principal" disabled={reservando} onClick={() => void reservar(elegido)}>
            {reservando ? "Reservando…" : "Reservar"}
          </button>
        </div>
      )}
    </>
  );
}
