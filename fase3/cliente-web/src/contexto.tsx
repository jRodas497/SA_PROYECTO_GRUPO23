import { createContext, useCallback, useContext, useEffect, useState } from "react";
import type { Api } from "./api";
import { esSesionTerminada, mensajeDe } from "./errores";
import type { Sesion, Usuario } from "./sesion";

export interface Aplicacion {
  api: Api;
  sesion: Sesion;
  usuario: Usuario;
}

export const Contexto = createContext<Aplicacion | null>(null);

export function useAplicacion(): Aplicacion {
  const valor = useContext(Contexto);
  if (!valor) throw new Error("falta el contexto de la aplicación");
  return valor;
}

export interface Carga<T> {
  datos?: T;
  falla?: unknown;
  recargar: () => void;
}

/** Carga datos al entrar a una pantalla y cancela la petición al salir. `clave` cambia cuando cambia lo que se pide */
export function useCarga<T>(clave: string, pedir: (signal: AbortSignal) => Promise<T>): Carga<T> {
  const [estado, setEstado] = useState<{ clave: string; datos?: T; falla?: unknown }>({ clave });
  const [vuelta, setVuelta] = useState(0);
  useEffect(() => {
    const control = new AbortController();
    pedir(control.signal).then(
      (datos) => control.signal.aborted || setEstado({ clave, datos }),
      (falla: unknown) => control.signal.aborted || setEstado((previo) => ({ clave, datos: previo.clave === clave ? previo.datos : undefined, falla })),
    );
    return () => control.abort();
    // `pedir` se crea en cada render; lo que decide una carga nueva es la clave
  }, [clave, vuelta]);
  const recargar = useCallback(() => setVuelta((v) => v + 1), []);
  return estado.clave === clave ? { datos: estado.datos, falla: estado.falla, recargar } : { recargar };
}

export function Cargando({ texto = "Cargando…" }: { texto?: string }) {
  return (
    <p className="cargando" role="status">
      {texto}
    </p>
  );
}

/** Un error con su salida: volver a entrar si terminó la sesión, o reintentar */
export function Falla({ falla, reintentar }: { falla: unknown; reintentar?: () => void }) {
  const { sesion } = useAplicacion();
  return (
    <div className="aviso aviso-falla" role="alert">
      <p>{mensajeDe(falla)}</p>
      {esSesionTerminada(falla) ? (
        <button type="button" onClick={() => void sesion.entrar()}>Entrar</button>
      ) : (
        reintentar && <button type="button" onClick={reintentar}>Reintentar</button>
      )}
    </div>
  );
}
