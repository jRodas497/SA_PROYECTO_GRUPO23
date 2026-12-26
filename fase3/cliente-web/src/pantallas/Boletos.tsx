import { useState } from "react";
import { useAplicacion } from "../contexto";
import { comprasDe, olvidarCompra } from "../guardado";

export function Boletos() {
  const { usuario } = useAplicacion();
  const [compras] = useState(() => {
    // Una reserva que venció sin pagarse no es una compra
    for (const c of comprasDe(usuario.id)) if (!c.ordenId && c.venceEn < Date.now()) olvidarCompra(usuario.id, c.reservaId);
    return comprasDe(usuario.id);
  });
  return (
    <>
      <h1>Mis boletos</h1>
      {compras.length === 0 && <p>Todavía no tienes compras en este teléfono. <a href="#/">Ver eventos</a></p>}
      <ul className="lista">
        {compras.map((c) => (
          <li key={c.reservaId}>
            <a className="tarjeta" href={`#/compra/${c.reservaId}`}>
              <strong>{c.evento}</strong>
              <span>{c.asiento}</span>
              {!c.ordenId && <span className="precio">Reserva sin pagar</span>}
            </a>
          </li>
        ))}
      </ul>
    </>
  );
}
