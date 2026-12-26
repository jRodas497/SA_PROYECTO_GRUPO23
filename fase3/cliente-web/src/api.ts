import { type Client, Code, ConnectError, createClient, type Interceptor, type Transport } from "@connectrpc/connect";
import { createGrpcWebTransport } from "@connectrpc/connect-web";
import { BoletosService } from "./gen/boletos_pb";
import { CatalogoService } from "./gen/catalogo_pb";
import { InventarioService } from "./gen/inventario_pb";
import { OrdenesService } from "./gen/ordenes_pb";
import type { Sesion } from "./sesion";

export interface Api {
  catalogo: Client<typeof CatalogoService>;
  inventario: Client<typeof InventarioService>;
  ordenes: Client<typeof OrdenesService>;
  boletos: Client<typeof BoletosService>;
}

export const CORRELACION = "x-correlation-id";

/** Pone el token en cada llamada y, si el servidor lo rechaza, lo renueva y repite una sola vez */
export function conToken(sesion: Sesion): Interceptor {
  return (siguiente) => async (peticion) => {
    const token = await sesion.token();
    if (!token) throw new ConnectError("sin sesión", Code.Unauthenticated);
    peticion.header.set("authorization", `Bearer ${token}`);
    try {
      return await siguiente(peticion);
    } catch (falla) {
      if (ConnectError.from(falla).code !== Code.Unauthenticated) throw falla;
      const nuevo = await sesion.renovar();
      if (!nuevo) throw falla;
      peticion.header.set("authorization", `Bearer ${nuevo}`);
      return siguiente(peticion);
    }
  };
}

/** Id de correlación por llamada, salvo que la pantalla ya haya puesto el de su compra */
export const conCorrelacion: Interceptor = (siguiente) => (peticion) => {
  if (!peticion.header.has(CORRELACION)) peticion.header.set(CORRELACION, crypto.randomUUID());
  return siguiente(peticion);
};

export function crearApi(transporte: Transport): Api {
  return {
    catalogo: createClient(CatalogoService, transporte),
    inventario: createClient(InventarioService, transporte),
    ordenes: createClient(OrdenesService, transporte),
    boletos: createClient(BoletosService, transporte),
  };
}

/** Transporte real: gRPC-Web binario contra la fachada Envoy, publicada en el mismo origen que esta página */
export function transporteReal(sesion: Sesion): Transport {
  return createGrpcWebTransport({
    baseUrl: location.origin,
    useBinaryFormat: true,
    defaultTimeoutMs: 8000,
    interceptors: [conCorrelacion, conToken(sesion)],
  });
}
