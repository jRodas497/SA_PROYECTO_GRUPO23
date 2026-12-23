import { Cargando, Falla, useAplicacion, useCarga } from "../contexto";
import { dinero, fecha } from "../formato";

export function Eventos() {
  const { api } = useAplicacion();
  const { datos, falla, recargar } = useCarga("eventos", (signal) => api.catalogo.listarEventos({}, { signal }));

  return (
    <>
      <h1>Eventos</h1>
      {falla !== undefined && <Falla falla={falla} reintentar={recargar} />}
      {!datos && falla === undefined && <Cargando />}
      {datos?.eventos.length === 0 && <p>Todavía no hay eventos a la venta.</p>}
      <ul className="lista">
        {datos?.eventos.map((evento) => {
          const precios = evento.zonas.flatMap((z) => (z.precio ? [z.precio] : []));
          const menor = precios.reduce<(typeof precios)[number] | undefined>(
            (a, b) => (!a || b.centavos < a.centavos ? b : a), undefined);
          return (
            <li key={evento.eventoId}>
              <a className="tarjeta" href={`#/evento/${evento.eventoId}`}>
                <strong>{evento.nombre}</strong>
                <span>{fecha(evento.fecha)}</span>
                <span>{evento.lugar}</span>
                {menor && <span className="precio">Desde {dinero(menor.centavos, menor.moneda)}</span>}
              </a>
            </li>
          );
        })}
      </ul>
    </>
  );
}
