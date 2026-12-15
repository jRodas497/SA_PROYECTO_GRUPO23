#!/usr/bin/env bash
# Prueba de humo por gRPC: salud, autenticación, cartelera e id de correlación
# Uso: ./scripts/prueba_humo.sh   (con MONOLITO_DIRECCION=host:puerto para probar otra dirección)
set -euo pipefail

# Dirección del monolito, carpeta de la fase y datos esperados
DIRECCION="${MONOLITO_DIRECCION:-127.0.0.1:19090}"
FASE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
USUARIOS=(comprador1 organizador1 admin1)
EVENTOS_ESPERADOS=3

# Herramientas necesarias
for herramienta in grpcurl python3; do
    command -v "$herramienta" >/dev/null || { echo "Falta instalar $herramienta" >&2; exit 2; }
done

# Carpeta privada fuera del repositorio para los tokens, que se borra al salir
umask 077
TEMPORAL="$(mktemp -d "${TMPDIR:-/tmp}/prueba_humo.XXXXXX")"
trap 'rm -rf "$TEMPORAL"' EXIT

FALLAS=0

# bien anota una comprobación superada
bien() {
    echo "OK    $1"
}

# mal anota una comprobación fallida y muestra el motivo sin cabeceras ni tokens
mal() {
    echo "FALLA $1"
    grep -E 'Code:|Message:|Failed to' <<<"${2:-}" | sed 's/^/      /' || true
    FALLAS=$((FALLAS + 1))
}

# llamar ejecuta grpcurl en modo detallado y junta la salida con los errores
llamar() {
    grpcurl -v -plaintext -max-time 15 -import-path "$FASE/proto" "$@" 2>&1 || true
}

# listar pide la cartelera al monolito con las opciones adicionales recibidas
listar() {
    llamar -proto catalogo.proto "$@" "$DIRECCION" ticketera.v1.CatalogoService/ListarEventos
}

# Salud, que es pública
salida="$(llamar -proto health.proto "$DIRECCION" grpc.health.v1.Health/Check)"
if grep -q '"status": "SERVING"' <<<"$salida"; then
    bien "salud sin token: SERVING"
else
    mal "salud sin token en $DIRECCION" "$salida"
fi

# Sin token se rechaza y la respuesta conserva el id de correlación
salida="$(listar -H "x-correlation-id: humo-sin-token-$$")"
if grep -q 'Code: Unauthenticated' <<<"$salida"; then
    bien "ListarEventos sin token: UNAUTHENTICATED"
else
    mal "ListarEventos sin token debía responder UNAUTHENTICATED" "$salida"
fi
if grep -qx "x-correlation-id: humo-sin-token-$$" <<<"$salida"; then
    bien "el rechazo devuelve el x-correlation-id enviado"
else
    mal "el rechazo no devolvió el x-correlation-id enviado"
fi

# Cada usuario de prueba ve la cartelera; el token se pasa por el entorno para que no aparezca en los argumentos
for usuario in "${USUARIOS[@]}"; do
    archivo="$TEMPORAL/$usuario"
    if ! "$FASE/scripts/token_usuario.py" "$usuario" --guardar "$archivo" >/dev/null; then
        mal "no se obtuvo el token de $usuario"
        continue
    fi
    # shellcheck disable=SC2016
    salida="$(TOKEN="$(<"$archivo")" listar -expand-headers -H 'authorization: Bearer ${TOKEN}' \
        -H "x-correlation-id: humo-$usuario-$$")"
    eventos="$(grep -c '"eventoId"' <<<"$salida" || true)"
    if [ "$eventos" -eq "$EVENTOS_ESPERADOS" ]; then
        bien "ListarEventos como $usuario: $eventos eventos"
    else
        mal "ListarEventos como $usuario devolvió $eventos eventos y se esperaban $EVENTOS_ESPERADOS" "$salida"
    fi
    if grep -qx "x-correlation-id: humo-$usuario-$$" <<<"$salida"; then
        bien "la respuesta a $usuario devuelve el x-correlation-id enviado"
    else
        mal "la respuesta a $usuario no devolvió el x-correlation-id enviado"
    fi
done

# Sin id en la petición, el servidor genera uno
salida="$(llamar -proto health.proto "$DIRECCION" grpc.health.v1.Health/Check)"
if grep -qE '^x-correlation-id: [A-Za-z0-9_:-]{1,64}$' <<<"$salida"; then
    bien "el servidor genera un x-correlation-id cuando no llega ninguno"
else
    mal "la respuesta no trae un x-correlation-id generado" "$salida"
fi

if [ "$FALLAS" -gt 0 ]; then
    echo "Prueba de humo con $FALLAS falla(s)"
    exit 1
fi
echo "Prueba de humo correcta"
