import { type User, UserManager, WebStorageStateStore } from "oidc-client-ts";
import type { Config } from "./config";

export const ROL_COMPRADOR = "comprador";
export const ROL_PERSONAL = "organizador-staff";

export interface Usuario {
  id: string;
  nombre: string;
  roles: ReadonlySet<string>;
}

/** Lo que las pantallas y el transporte necesitan de la sesión; en las pruebas y en el modo simulado se reemplaza */
export interface Sesion {
  usuario(): Usuario | null;
  /** Token de acceso vigente, renovado si estaba por vencer; null si hay que volver a entrar */
  token(): Promise<string | null>;
  /** Pide un token nuevo aunque el actual parezca vigente; null si la sesión de Keycloak terminó */
  renovar(): Promise<string | null>;
  entrar(): Promise<void>;
  salir(): Promise<void>;
}

/** Los roles solo deciden qué pantallas se muestran. Quien autoriza es el servidor, que valida la firma del token */
export function rolesDe(token: string): Set<string> {
  try {
    const cuerpo = token.split(".")[1] ?? "";
    const bytes = Uint8Array.from(atob(cuerpo.replace(/-/g, "+").replace(/_/g, "/")), (c) => c.charCodeAt(0));
    const roles: unknown = JSON.parse(new TextDecoder().decode(bytes))?.realm_access?.roles;
    return new Set(Array.isArray(roles) ? roles.filter((r) => typeof r === "string") : []);
  } catch {
    return new Set();
  }
}

/**
 * Sesión con Keycloak: Authorization Code con PKCE (S256) como cliente público, sin secreto. Los tokens quedan en
 * sessionStorage: sobreviven a recargar la página, pero no a cerrar la pestaña, y ninguna otra pestaña los ve.
 */
export async function abrirSesion(config: Config): Promise<Sesion> {
  const raiz = `${location.origin}/`;
  const almacen = new WebStorageStateStore({ store: sessionStorage });
  const gestor = new UserManager({
    authority: config.emisor,
    client_id: config.cliente,
    redirect_uri: raiz,
    post_logout_redirect_uri: raiz,
    response_type: "code",
    scope: "openid",
    userStore: almacen,
    stateStore: almacen,
    automaticSilentRenew: false,
    monitorSession: false,
  });

  const parametros = new URLSearchParams(location.search);
  if (parametros.has("state") && (parametros.has("code") || parametros.has("error"))) {
    let destino = "#/";
    try {
      const recibido = await gestor.signinRedirectCallback();
      if (typeof recibido.state === "string" && recibido.state.startsWith("#/")) destino = recibido.state;
    } catch (falla) {
      // Código ya usado (botón atrás), acceso cancelado o estado de otra pestaña: se sigue sin sesión
      console.warn("No se completó el inicio de sesión:", falla instanceof Error ? falla.message : "desconocido");
    } finally {
      // El código y el estado salen de la barra de direcciones y del historial
      history.replaceState(null, "", raiz + destino);
    }
  } else if (location.search) {
    history.replaceState(null, "", raiz + location.hash);
  }
  await gestor.clearStaleState();

  let actual: User | null = await gestor.getUser();
  gestor.events.addUserLoaded((u) => void (actual = u));
  gestor.events.addUserUnloaded(() => void (actual = null));

  let renovacion: Promise<string | null> | null = null;
  const renovar = () => {
    // Varias llamadas a la vez comparten una sola renovación: Keycloak puede invalidar un refresh token ya usado
    renovacion ??= gestor
      .signinSilent()
      .then((u) => u?.access_token ?? null)
      .catch(async () => {
        await gestor.removeUser();
        return null;
      })
      .finally(() => (renovacion = null));
    return renovacion;
  };

  return {
    usuario() {
      if (!actual) return null;
      return {
        id: actual.profile.sub,
        nombre: actual.profile.name ?? actual.profile.preferred_username ?? "Mi cuenta",
        roles: rolesDe(actual.access_token),
      };
    },
    async token() {
      if (!actual) return null;
      return (actual.expires_in ?? 0) > 20 ? actual.access_token : renovar();
    },
    renovar,
    entrar: () => gestor.signinRedirect({ state: location.hash || "#/" }),
    salir: () => gestor.signoutRedirect(),
  };
}
