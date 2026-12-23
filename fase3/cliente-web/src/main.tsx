import { createRoot } from "react-dom/client";
import { crearApi, transporteReal } from "./api";
import { App } from "./App";
import { cargarConfig } from "./config";
import { abrirSesion } from "./sesion";
import "./estilos.css";

const raiz = createRoot(document.getElementById("raiz") as HTMLElement);

async function arrancar() {
  // npm run simulado: sin Keycloak ni servicios. La condición es constante, así que no entra en la imagen
  if (import.meta.env.MODE === "simulado") {
    const { apiSimulada, sesionSimulada } = await import("./simulado");
    raiz.render(<App api={apiSimulada()} sesion={sesionSimulada()} />);
    return;
  }
  const sesion = await abrirSesion(await cargarConfig());
  raiz.render(<App api={crearApi(transporteReal(sesion))} sesion={sesion} />);
}

arrancar().catch((falla: unknown) => {
  console.error("No arrancó el cliente:", falla);
  raiz.render(
    <main className="bienvenida">
      <h1>No pudimos abrir Ticketera</h1>
      <p>Revisa tu conexión y vuelve a cargar la página.</p>
      <button type="button" className="principal ancho" onClick={() => location.reload()}>Volver a cargar</button>
    </main>,
  );
});
