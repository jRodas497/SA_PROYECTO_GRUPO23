#!/usr/bin/env bash
# Crea los Secrets del clúster (acuerdos-infra §7) sin escribir valores en Git, en la consola ni en la línea de comandos.
# Uso: infra/secretos/crear-secretos.sh [--rotar] [archivo.env]
#   Sin --rotar: crea solo los Secrets que faltan; uno existente no se toca.
#   Con --rotar: reemplaza también los existentes con los valores del archivo (las variables vacías conservan su valor).
#   Después de rotar contraseñas de base de datos: volver a correr el Job postgres-bases y reiniciar los servicios.
#   La del administrador de PostgreSQL solo se aplica al inicializar el volumen: para cambiarla después hay que hacer
#   ALTER ROLE dentro de postgres-0 y luego rotar el Secret.
# El archivo por defecto es infra/secretos/secretos.env (copia de plantilla.env, fuera de Git).
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
ROTAR=no
if [ "${1:-}" = "--rotar" ]; then ROTAR=si; shift; fi
ARCHIVO=${1:-$DIR/secretos.env}

if [ -f "$ARCHIVO" ]; then
    if [ "$(stat -c %a "$ARCHIVO")" != "600" ]; then
        echo "AVISO: $ARCHIVO debería tener permisos 600 (chmod 600 $ARCHIVO)" >&2
    fi
    set -a
    # shellcheck disable=SC1090
    . "$ARCHIVO"
    set +a
else
    echo "No existe $ARCHIVO: se generan valores al azar para lo que falte" >&2
fi

aleatoria() { head -c 24 /dev/urandom | base64 | tr -d '/+=' | head -c 28; }
b64() { printf '%s' "$1" | base64 -w0; }

# existente NAMESPACE SECRET CLAVE: valor actual de un Secret, o vacío si no existe
existente() {
    kubectl -n "$1" get secret "$2" -o "jsonpath={.data.$3}" 2>/dev/null | base64 -d 2>/dev/null || true
}

# valor VARIABLE NAMESPACE SECRET CLAVE [por_defecto]: archivo > Secret existente > por defecto > al azar
valor() {
    local variable=$1 ns=$2 secreto=$3 clave=$4 defecto=${5:-}
    local v=${!variable:-}
    [ -n "$v" ] || v=$(existente "$ns" "$secreto" "$clave")
    [ -n "$v" ] || v=$defecto
    [ -n "$v" ] || v=$(aleatoria)
    printf '%s' "$v"
}

# aplicar NAMESPACE NOMBRE clave=valor...: crea el Secret por stdin; los valores no pasan por argv de kubectl
aplicar() {
    local ns=$1 nombre=$2; shift 2
    if [ "$ROTAR" = no ] && kubectl -n "$ns" get secret "$nombre" >/dev/null 2>&1; then
        echo "  $ns/$nombre ya existe: se conserva"
        return
    fi
    {
        printf 'apiVersion: v1\nkind: Secret\nmetadata:\n  name: %s\n  namespace: %s\n' "$nombre" "$ns"
        printf '  labels:\n    app.kubernetes.io/part-of: ticketera\ntype: Opaque\ndata:\n'
        local par
        for par in "$@"; do
            printf '  %s: %s\n' "${par%%=*}" "$(b64 "${par#*=}")"
        done
    } | kubectl apply -f - >/dev/null
    echo "  $ns/$nombre aplicado"
}

echo "Secrets de datos"
PG_USUARIO=$(valor POSTGRES_ADMIN_USUARIO datos postgres-admin usuario administrador)
PG_CONTRASENA=$(valor POSTGRES_ADMIN_CONTRASENA datos postgres-admin contrasena)
C_MONOLITO=$(valor CONTRASENA_BD_MONOLITO datos postgres-roles monolito)
C_INVENTARIO=$(valor CONTRASENA_BD_INVENTARIO datos postgres-roles inventario)
C_PAGOS=$(valor CONTRASENA_BD_PAGOS datos postgres-roles pagos)
C_KEYCLOAK=$(valor CONTRASENA_BD_KEYCLOAK datos postgres-roles keycloak)
C_REDIS=$(valor REDIS_CONTRASENA datos redis contrasena)
aplicar datos postgres-admin "usuario=$PG_USUARIO" "contrasena=$PG_CONTRASENA"
aplicar datos postgres-roles "monolito=$C_MONOLITO" "inventario=$C_INVENTARIO" "pagos=$C_PAGOS" "keycloak=$C_KEYCLOAK"
aplicar datos redis "contrasena=$C_REDIS"

# La contraseña de cada rol es la misma en datos (para crearlo) y en el namespace de quien lo usa
echo "Secrets de aplicacion"
aplicar aplicacion monolito-bd "usuario=monolito" "contrasena=$C_MONOLITO"
aplicar aplicacion inventario-bd "usuario=inventario" "contrasena=$C_INVENTARIO"
aplicar aplicacion pagos-bd "usuario=pagos" "contrasena=$C_PAGOS"
aplicar aplicacion redis "contrasena=$C_REDIS"

echo "Secrets de plataforma"
aplicar plataforma keycloak-bd "usuario=keycloak" "contrasena=$C_KEYCLOAK"
aplicar plataforma keycloak-admin \
    "usuario=$(valor KEYCLOAK_ADMIN_USUARIO plataforma keycloak-admin usuario administrador)" \
    "contrasena=$(valor KEYCLOAK_ADMIN_CONTRASENA plataforma keycloak-admin contrasena)"
aplicar plataforma keycloak-usuarios-prueba \
    "contrasena=$(valor KEYCLOAK_CONTRASENA_USUARIOS_PRUEBA plataforma keycloak-usuarios-prueba contrasena)"

echo "Secrets de observabilidad"
aplicar observabilidad grafana-admin \
    "admin-user=$(valor GRAFANA_ADMIN_USUARIO observabilidad grafana-admin admin-user administrador)" \
    "admin-password=$(valor GRAFANA_ADMIN_CONTRASENA observabilidad grafana-admin admin-password)"

if [ -n "${REGISTRO_USUARIO:-}" ] && [ -n "${REGISTRO_TOKEN:-}" ]; then
    echo "Credencial del registro de imágenes"
    servidor=${REGISTRO_SERVIDOR:-ghcr.io}
    auth=$(b64 "$REGISTRO_USUARIO:$REGISTRO_TOKEN")
    config=$(printf '{"auths":{"%s":{"auth":"%s"}}}' "$servidor" "$auth")
    if [ "$ROTAR" = no ] && kubectl -n aplicacion get secret registro-imagenes >/dev/null 2>&1; then
        echo "  aplicacion/registro-imagenes ya existe: se conserva"
    else
        printf 'apiVersion: v1\nkind: Secret\nmetadata:\n  name: registro-imagenes\n  namespace: aplicacion\ntype: kubernetes.io/dockerconfigjson\ndata:\n  .dockerconfigjson: %s\n' \
            "$(b64 "$config")" | kubectl apply -f - >/dev/null
        echo "  aplicacion/registro-imagenes aplicado"
    fi
else
    echo "Sin REGISTRO_USUARIO/REGISTRO_TOKEN: no se crea registro-imagenes (registro público)"
fi

echo "Listo. Los valores no se muestran; para leer uno: kubectl -n <ns> get secret <nombre> -o jsonpath='{.data.<clave>}' | base64 -d"
