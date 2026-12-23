/** Configuración que depende del sitio. La sirve nginx en /config.json, así la misma imagen vale para cualquier dominio */
export interface Config {
  /** URL pública del realm: el mismo valor que validan los servicios en el iss del token */
  emisor: string;
  cliente: string;
}

export async function cargarConfig(): Promise<Config> {
  const respuesta = await fetch("/config.json", { cache: "no-store" });
  if (!respuesta.ok) throw new Error(`config.json respondió ${respuesta.status}`);
  const config = (await respuesta.json()) as Partial<Config>;
  if (!config.emisor || !config.cliente) throw new Error("config.json no tiene emisor o cliente");
  return { emisor: config.emisor, cliente: config.cliente };
}
