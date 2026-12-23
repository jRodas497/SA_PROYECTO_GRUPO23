import { useEffect, useState } from "react";
import { type Compra as DatosDeCompra, pagar, seguirOrden } from "../compra";
import { Cargando, Falla, useAplicacion } from "../contexto";
import { razonDe } from "../errores";
import { dinero } from "../formato";
import { EstadoOrden, type Orden } from "../gen/ordenes_pb";
import { comprasDe, guardarCompra } from "../guardado";
import { Qr } from "../Qr";

export function Compra({ reservaId }: { reservaId: string }) {
  const { usuario } = useAplicacion();
  const [compra, setCompra] = useState(() => comprasDe(usuario.id).find((c) => c.reservaId === reservaId));
  if (!compra) {
    return <p>Esta compra no está guardada en este teléfono. <a href="#/">Ver eventos</a></p>;
  }
  const guardar = (nueva: DatosDeCompra) => {
    guardarCompra(usuario.id, nueva);
    setCompra(nueva);
  };
  return compra.ordenId ? <Seguimiento compra={compra} /> : <Pago compra={compra} alCrear={guardar} />;
}

function Resumen({ compra }: { compra: DatosDeCompra }) {
  return (
    <dl className="resumen">
      <dt>Evento</dt><dd>{compra.evento}</dd>
      <dt>Asiento</dt><dd>{compra.asiento}</dd>
      <dt>Total</dt><dd>{dinero(compra.centavos, compra.moneda)}</dd>
    </dl>
  );
}

function Pago({ compra, alCrear }: { compra: DatosDeCompra; alCrear: (c: DatosDeCompra) => void }) {
  const { api } = useAplicacion();
  const [ahora, setAhora] = useState(Date.now);
  const [pagando, setPagando] = useState(false);
  const [falla, setFalla] = useState<unknown>();
  const restante = Math.max(0, Math.ceil((compra.venceEn - ahora) / 1000));

  useEffect(() => {
    const reloj = setInterval(() => setAhora(Date.now()), 1000);
    return () => clearInterval(reloj);
  }, []);

  async function confirmar() {
    setPagando(true);
    setFalla(undefined);
    try {
      const orden = await pagar(api, compra);
      alCrear({ ...compra, ordenId: orden.ordenId });
    } catch (error) {
      setFalla(error);
      setPagando(false);
    }
  }

  // El vencimiento lo decide el servidor. Aquí solo se avisa, porque el reloj del teléfono puede estar mal
  const vencida = restante === 0 || razonDe(falla) === "RESERVA_NO_VIGENTE";
  return (
    <>
      <h1>Confirma tu compra</h1>
      <Resumen compra={compra} />
      {vencida && !pagando ? (
        <div className="aviso aviso-falla" role="alert">
          <p>Se acabó el tiempo de tu reserva y el asiento quedó libre.</p>
          <a className="boton principal" href={`#/evento/${compra.eventoId}`}>Elegir otro asiento</a>
        </div>
      ) : (
        <>
          <p className="reloj" role="timer">
            Tu asiento está apartado por <b>{Math.floor(restante / 60)}:{String(restante % 60).padStart(2, "0")}</b>
          </p>
          {falla !== undefined && <Falla falla={falla} />}
          <button type="button" className="principal ancho" disabled={pagando} onClick={() => void confirmar()}>
            {pagando ? "Enviando el pago…" : `Pagar ${dinero(compra.centavos, compra.moneda)}`}
          </button>
          <p className="nota">El pago es simulado: no se piden datos de tarjeta ni se cobra dinero.</p>
        </>
      )}
    </>
  );
}

type Resultado = { orden: Orden | null } | { falla: unknown };

function Seguimiento({ compra }: { compra: DatosDeCompra }) {
  const { api } = useAplicacion();
  const [resultado, setResultado] = useState<Resultado>();
  const [vuelta, setVuelta] = useState(0);

  useEffect(() => {
    const control = new AbortController();
    setResultado(undefined);
    seguirOrden(api, compra, control.signal).then(
      (orden) => control.signal.aborted || setResultado({ orden }),
      (falla: unknown) => control.signal.aborted || setResultado({ falla }),
    );
    return () => control.abort();
  }, [api, compra, vuelta]);

  const reintentar = () => setVuelta((v) => v + 1);
  if (!resultado) {
    return <><h1>Tu compra</h1><Resumen compra={compra} /><Cargando texto="Confirmando el pago y tu asiento…" /></>;
  }
  if ("falla" in resultado) {
    return <><h1>Tu compra</h1><Resumen compra={compra} /><Falla falla={resultado.falla} reintentar={reintentar} /></>;
  }
  const { orden } = resultado;
  if (!orden) {
    return (
      <>
        <h1>Tu compra sigue en proceso</h1>
        <Resumen compra={compra} />
        <div className="aviso">
          <p>Está tardando más de lo normal. No pagues otra vez: queda guardada en Mis boletos.</p>
          <button type="button" onClick={reintentar}>Consultar de nuevo</button>
        </div>
      </>
    );
  }
  if (orden.estado === EstadoOrden.COMPLETADA && orden.codigoQr) {
    return (
      <>
        <h1>Tu boleto</h1>
        <article className="boleto">
          <header>
            <strong>{compra.evento}</strong>
            <span>{compra.asiento}</span>
          </header>
          <Qr texto={orden.codigoQr} />
          <footer>
            <span>Muestra este código en la entrada. Sirve una sola vez: no lo compartas.</span>
            <small>Boleto {orden.boletoId}</small>
          </footer>
        </article>
      </>
    );
  }
  const [titulo, detalle] = SIN_BOLETO[orden.estado] ?? ["No pudimos completar tu compra", "Vuelve a intentarlo con otro asiento."];
  return (
    <>
      <h1>{titulo}</h1>
      <Resumen compra={compra} />
      <div className="aviso aviso-falla" role="alert">
        <p>{detalle}</p>
        <a className="boton principal" href={`#/evento/${compra.eventoId}`}>Elegir asiento</a>
      </div>
    </>
  );
}

const SIN_BOLETO: Partial<Record<EstadoOrden, [string, string]>> = {
  [EstadoOrden.RECHAZADA]: ["El pago fue rechazado", "No se hizo ningún cobro y tu asiento quedó libre."],
  [EstadoOrden.EXPIRADA]: ["Tu reserva venció", "El pago no llegó a tiempo y el asiento quedó libre."],
  [EstadoOrden.COMPENSADA]: ["Devolvimos tu pago", "El pago llegó cuando el asiento ya no estaba apartado, así que lo revertimos completo."],
};
