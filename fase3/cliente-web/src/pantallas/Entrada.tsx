import { type FormEvent, useCallback, useEffect, useRef, useState } from "react";
import { Cargando, Falla, useAplicacion, useCarga } from "../contexto";
import { fecha, hora, nombreDeAsiento } from "../formato";
import { ResultadoValidacion, type ValidarBoletoResponse } from "../gen/boletos_pb";
import { leerQr, mensajeDeCamara } from "../lector";

/** Vista del personal: elige el evento de su puerta y escanea. El permiso lo exige el servidor en cada llamada */
export function Entrada({ eventoId }: { eventoId?: string }) {
  const { api } = useAplicacion();
  const { datos, falla, recargar } = useCarga("entrada", (signal) => api.catalogo.listarEventos({}, { signal }));
  if (!datos) return falla !== undefined ? <Falla falla={falla} reintentar={recargar} /> : <Cargando />;
  const evento = datos.eventos.find((e) => e.eventoId === eventoId);
  if (!evento) {
    return (
      <>
        <h1>Entrada</h1>
        <p>¿Qué evento atiendes?</p>
        <ul className="lista">
          {datos.eventos.map((e) => (
            <li key={e.eventoId}>
              <a className="tarjeta" href={`#/entrada/${e.eventoId}`}><strong>{e.nombre}</strong><span>{fecha(e.fecha)}</span></a>
            </li>
          ))}
        </ul>
      </>
    );
  }
  const zonas = new Map(evento.zonas.map((z) => [z.zonaId, z.nombre]));
  return <Puerta key={evento.eventoId} eventoId={evento.eventoId} nombre={evento.nombre} zonas={zonas} />;
}

/** Una lectura de la cámara. Su id se conserva al reintentar, para que una respuesta perdida no deje a nadie afuera */
interface Lectura {
  codigo: string;
  escaneoId: string;
}

function Puerta({ eventoId, nombre, zonas }: { eventoId: string; nombre: string; zonas: Map<string, string> }) {
  const { api } = useAplicacion();
  const video = useRef<HTMLVideoElement>(null);
  const [turno, setTurno] = useState(0);
  const [lectura, setLectura] = useState<Lectura>();
  const [respuesta, setRespuesta] = useState<ValidarBoletoResponse>();
  const [falla, setFalla] = useState<unknown>();
  const [sinCamara, setSinCamara] = useState<string>();
  const asientos = useCarga(`asientos-${eventoId}`, (signal) => api.inventario.obtenerDisponibilidad({ eventoId }, { signal }));

  const validar = useCallback(async (nueva: Lectura) => {
    setLectura(nueva);
    setFalla(undefined);
    try {
      const recibida = await api.boletos.validarBoleto({ codigoQr: nueva.codigo, eventoId, escaneoId: nueva.escaneoId });
      setRespuesta(recibida);
      navigator.vibrate?.(recibida.resultado === ResultadoValidacion.ACEPTADO ? 120 : [80, 60, 80, 60, 80]);
    } catch (error) {
      setFalla(error);
    }
  }, [api, eventoId]);

  useEffect(() => {
    if (lectura || !video.current) return;
    const control = new AbortController();
    leerQr(video.current, control.signal).then(
      (codigo) => control.signal.aborted || void validar({ codigo, escaneoId: crypto.randomUUID() }),
      (error: unknown) => control.signal.aborted || setSinCamara(mensajeDeCamara(error)),
    );
    return () => control.abort();
  }, [turno, lectura, validar]);

  const siguiente = () => {
    setLectura(undefined);
    setRespuesta(undefined);
    setFalla(undefined);
    setTurno((t) => t + 1);
  };

  function escribir(envio: FormEvent<HTMLFormElement>) {
    envio.preventDefault();
    const codigo = String(new FormData(envio.currentTarget).get("codigo") ?? "").trim();
    if (codigo) void validar({ codigo, escaneoId: crypto.randomUUID() });
  }

  if (respuesta) {
    const asiento = asientos.datos?.asientos.find((a) => a.asientoId === respuesta.asientoId);
    const lugar = asiento && nombreDeAsiento(asiento, zonas.get(asiento.zonaId) ?? "Zona");
    const [clase, titulo, detalle] = veredicto(respuesta);
    return (
      <section className={`veredicto ${clase}`} role="alert">
        <h1>{titulo}</h1>
        {lugar && <p className="lugar">{lugar}</p>}
        <p>{detalle}</p>
        <button type="button" className="principal ancho" onClick={siguiente} autoFocus>Escanear el siguiente</button>
      </section>
    );
  }
  return (
    <>
      <h1>Entrada</h1>
      <p className="detalle">{nombre} · <a href="#/entrada">Cambiar evento</a></p>
      {falla !== undefined && lectura ? (
        <>
          <Falla falla={falla} reintentar={() => void validar(lectura)} />
          <button type="button" onClick={siguiente}>Escanear otro boleto</button>
        </>
      ) : lectura ? (
        <Cargando texto="Validando el boleto…" />
      ) : (
        <>
          {sinCamara ? <p className="aviso">{sinCamara}</p> : <p>Apunta la cámara al código del boleto.</p>}
          <video ref={video} className="camara" muted playsInline hidden={sinCamara !== undefined} />
          <details open={sinCamara !== undefined}>
            <summary>Escribir el código</summary>
            <form onSubmit={escribir}>
              <label htmlFor="codigo">Código del boleto</label>
              <input id="codigo" name="codigo" autoComplete="off" autoCapitalize="off" spellCheck={false} />
              <button type="submit">Validar</button>
            </form>
          </details>
        </>
      )}
    </>
  );
}

function veredicto(respuesta: ValidarBoletoResponse): [string, string, string] {
  switch (respuesta.resultado) {
    case ResultadoValidacion.ACEPTADO:
      return ["pasa", "Puede entrar", "Boleto válido. Quedó marcado como usado."];
    case ResultadoValidacion.YA_USADO:
      return ["no-pasa", "Boleto ya usado", `Alguien entró con este boleto el ${hora(respuesta.usadoEn)}`];
    case ResultadoValidacion.OTRO_EVENTO:
      return ["no-pasa", "Es de otro evento", "El boleto es real, pero no es para este evento. No se marcó como usado."];
    default:
      return ["no-pasa", "Boleto no reconocido", "Este código no corresponde a ningún boleto emitido."];
  }
}
