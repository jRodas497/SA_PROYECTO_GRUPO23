import { render } from "@testing-library/react";
import { App } from "../src/App";
import type { Api } from "../src/api";
import type { Sesion } from "../src/sesion";
import { sesionSimulada } from "../src/simulado";

export function abrir(ruta: string, api: Api, sesion: Sesion = sesionSimulada()) {
  location.hash = ruta;
  return render(<App api={api} sesion={sesion} />);
}
