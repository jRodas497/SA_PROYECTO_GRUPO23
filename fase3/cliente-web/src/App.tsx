import { useEffect, useState } from "react";
import type { Api } from "./api";
import { Contexto } from "./contexto";
import { Boletos } from "./pantallas/Boletos";
import { Compra } from "./pantallas/Compra";
import { Entrada } from "./pantallas/Entrada";
import { Evento } from "./pantallas/Evento";
import { Eventos } from "./pantallas/Eventos";
import { ROL_COMPRADOR, ROL_PERSONAL, type Sesion } from "./sesion";

function useRuta(): string[] {
  const leer = () => location.hash.replace(/^#\/?/, "");
  const [ruta, setRuta] = useState(leer);
  useEffect(() => {
    const cambiar = () => {
      setRuta(leer());
      window.scrollTo(0, 0);
    };
    addEventListener("hashchange", cambiar);
    return () => removeEventListener("hashchange", cambiar);
  }, []);
  return ruta.split("/");
}

export function App({ api, sesion }: { api: Api; sesion: Sesion }) {
  const [seccion, id = ""] = useRuta();
  const usuario = sesion.usuario();
  if (!usuario) {
    return (
      <main className="bienvenida">
        <h1>Tu lugar en el concierto, desde el teléfono</h1>
        <p>Elige tu asiento, paga y entra con un código QR.</p>
        <button type="button" className="principal ancho" onClick={() => void sesion.entrar()}>Entrar</button>
      </main>
    );
  }
  const comprador = usuario.roles.has(ROL_COMPRADOR);
  const personal = usuario.roles.has(ROL_PERSONAL);
  return (
    <Contexto value={{ api, sesion, usuario }}>
      <header className="cabecera">
        <a href="#/" className="marca">Ticketera</a>
        <button type="button" onClick={() => void sesion.salir()}>Salir</button>
      </header>
      <main>
        {seccion === "evento" && id ? <Evento key={id} eventoId={id} />
          : seccion === "compra" && id ? <Compra key={id} reservaId={id} />
          : seccion === "boletos" ? <Boletos />
          : seccion === "entrada" && personal ? <Entrada eventoId={id || undefined} />
          : <Eventos />}
      </main>
      <nav className="pestanas" aria-label="Secciones">
        <a href="#/" aria-current={!seccion || seccion === "evento" ? "page" : undefined}>Eventos</a>
        {comprador && <a href="#/boletos" aria-current={seccion === "boletos" || seccion === "compra" ? "page" : undefined}>Mis boletos</a>}
        {personal && <a href="#/entrada" aria-current={seccion === "entrada" ? "page" : undefined}>Entrada</a>}
      </nav>
    </Contexto>
  );
}
