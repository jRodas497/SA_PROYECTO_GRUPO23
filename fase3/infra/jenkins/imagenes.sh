#!/bin/sh
# imagenes.sh revisa, construye y publica las cinco imágenes con la etiqueta del commit; revisar y token corren en un contenedor con curl, construir y publicar en el de Docker
# Uso: ETIQUETA=<sha12> [PUBLICAR=si REGISTRO_IMAGENES=<prefijo> AUDIENCIA=<audiencia> CUENTA_SERVICIO=<cuenta>] imagenes.sh revisar|construir|token|publicar
# shellcheck disable=SC1091
set -eu

# DIR es la carpeta de este script
DIR=$(cd "$(dirname "$0")" && pwd)
# RAIZ es la raíz del repositorio, desde donde se toman los contextos de construcción
RAIZ=$(cd "$DIR/../../.." && pwd)
. "$DIR/carpeta-servicios.env"
# ESTADO guarda entre contenedores la lista de imágenes faltantes y el token del registro
ESTADO=${ESTADO:-/run/entrega}
# URL_AR es la API de Artifact Registry donde se consulta si una etiqueta ya existe
URL_AR=${URL_AR:-https://artifactregistry.googleapis.com/v1}
# TOKEN_REGISTRO es el script que cambia el token proyectado por un token de la cuenta de Jenkins
TOKEN_REGISTRO=$RAIZ/fase3/infra/registro/token-registro.sh

# imagenes lista nombre, contexto y Dockerfile de cada imagen, en el orden de construcción
imagenes() {
    printf '%s %s %s\n' \
        monolito "$CARPETA_SERVICIOS" "$CARPETA_SERVICIOS/monolito/Dockerfile" \
        inventario "$CARPETA_SERVICIOS" "$CARPETA_SERVICIOS/servicios/inventario/Dockerfile" \
        pagos "$CARPETA_SERVICIOS" "$CARPETA_SERVICIOS/servicios/pagos/Dockerfile" \
        cliente-web fase3/cliente-web fase3/cliente-web/Dockerfile \
        detector fase3/detector fase3/detector/Dockerfile
}

# referencia arma el nombre completo de una imagen con su etiqueta
referencia() {
    printf '%s/ticketera-%s:%s\n' "${REGISTRO_IMAGENES:-local}" "$1" "$ETIQUETA"
}

# partes separa el prefijo del registro en ubicación, proyecto y repositorio, o falla si no es de Artifact Registry
partes() {
    case $REGISTRO_IMAGENES in
        ?*-docker.pkg.dev/?*/?*) ;;
        *)
            echo "REGISTRO_IMAGENES debe tener la forma <ubicación>-docker.pkg.dev/<proyecto>/<repositorio>" >&2
            exit 2
            ;;
    esac
    servidor=${REGISTRO_IMAGENES%%/*}
    resto=${REGISTRO_IMAGENES#*/}
    UBICACION=${servidor%-docker.pkg.dev}
    PROYECTO=${resto%%/*}
    REPOSITORIO=${resto#*/}
    case $REPOSITORIO in
        */* | "")
            echo "REGISTRO_IMAGENES termina en el repositorio, sin más carpetas" >&2
            exit 2
            ;;
    esac
}

# consultar imprime el código HTTP de un GET a la API de Artifact Registry, o 000 si no hubo respuesta
consultar() {
    printf 'Authorization: Bearer %s\n' "$TOKEN" |
        curl -sS --max-time 20 -o /dev/null -w '%{http_code}' -H @- "$1" || true
}

# explicar traduce un código HTTP inesperado en un mensaje de error
explicar() {
    case $1 in
        000 | "") motivo="sin respuesta (red, DNS o salida a internet)" ;;
        401 | 403) motivo="sin permiso (token vencido o falta artifactregistry.writer)" ;;
        404) motivo="no existe (revisar REGISTRO_IMAGENES)" ;;
        *) motivo="respuesta $1 de Artifact Registry" ;;
    esac
    echo "No se pudo consultar $2: $motivo" >&2
}

# faltantes imprime la lista que dejó revisar, o falla si revisar no corrió
faltantes() {
    if [ ! -f "$ESTADO/faltantes" ]; then
        echo "Falta $ESTADO/faltantes: primero va imagenes.sh revisar" >&2
        exit 1
    fi
    cat "$ESTADO/faltantes"
}

# revisar deja en ESTADO las imágenes que no están en el registro; un error de red o de permisos hace fallar
revisar() {
    mkdir -p "$ESTADO"
    rm -f "$ESTADO/faltantes"
    if [ "$PUBLICAR" != si ]; then
        imagenes | cut -d' ' -f1 >"$ESTADO/faltantes.tmp"
        mv "$ESTADO/faltantes.tmp" "$ESTADO/faltantes"
        echo "Rama sin publicación: se construyen las cinco imágenes sin consultar el registro"
        return
    fi
    partes
    TOKEN=$(sh "$TOKEN_REGISTRO")
    base=$URL_AR/projects/$PROYECTO/locations/$UBICACION/repositories/$REPOSITORIO
    codigo=$(consultar "$base")
    if [ "$codigo" != 200 ]; then
        explicar "$codigo" "el repositorio $REGISTRO_IMAGENES"
        exit 1
    fi
    : >"$ESTADO/faltantes.tmp"
    for nombre in $(imagenes | cut -d' ' -f1); do
        codigo=$(consultar "$base/packages/ticketera-$nombre/tags/$ETIQUETA")
        case $codigo in
            200) echo "existe  $(referencia "$nombre"): se salta" ;;
            404)
                echo "falta   $(referencia "$nombre")"
                echo "$nombre" >>"$ESTADO/faltantes.tmp"
                ;;
            *)
                rm -f "$ESTADO/faltantes.tmp"
                explicar "$codigo" "$(referencia "$nombre")"
                exit 1
                ;;
        esac
    done
    mv "$ESTADO/faltantes.tmp" "$ESTADO/faltantes"
}

# construir crea con Docker las imágenes que dejó revisar, sin publicarlas
construir() {
    lista=$(faltantes)
    if [ -z "$lista" ]; then
        echo "Todas las imágenes ya existen: no se construye nada"
        return
    fi
    cd "$RAIZ"
    imagenes | while read -r nombre contexto archivo; do
        printf '%s\n' "$lista" | grep -qx "$nombre" || continue
        imagen=$(referencia "$nombre")
        echo "== construye $imagen"
        docker buildx build --file "$archivo" --tag "$imagen" --build-arg VERSION="$ETIQUETA" \
            --label org.opencontainers.image.revision="${GIT_COMMIT:-$ETIQUETA}" \
            --label org.opencontainers.image.source="${GIT_URL:-}" \
            --load "$contexto"
    done
}

# token pide un token de 30 minutos justo antes de publicar y lo deja en ESTADO, legible solo por su dueño
token() {
    if [ "$PUBLICAR" != si ]; then
        echo "Rama sin publicación: no se pide token"
        return
    fi
    lista=$(faltantes)
    if [ -z "$lista" ]; then
        echo "Todas las imágenes ya existen: no se pide token"
        return
    fi
    partes
    umask 077
    if ! sh "$TOKEN_REGISTRO" >"$ESTADO/token.tmp"; then
        rm -f "$ESTADO/token.tmp"
        exit 1
    fi
    mv "$ESTADO/token.tmp" "$ESTADO/token"
}

# limpiar borra el token y cierra la sesión del registro al salir de publicar
limpiar() {
    rm -f "$ESTADO/token"
    docker logout "$SERVIDOR" >/dev/null 2>&1 || true
}

# publicar entra al registro con el token de ESTADO, lo borra y sube las imágenes construidas
publicar() {
    if [ "$PUBLICAR" != si ]; then
        echo "Rama sin publicación: las imágenes quedan solo en el agente"
        return
    fi
    lista=$(faltantes)
    if [ -z "$lista" ]; then
        echo "Todas las imágenes ya existen: no se publica nada"
        return
    fi
    if [ ! -s "$ESTADO/token" ]; then
        echo "Falta el token en $ESTADO/token: primero va imagenes.sh token" >&2
        exit 1
    fi
    partes
    SERVIDOR=${REGISTRO_IMAGENES%%/*}
    trap limpiar EXIT
    docker login "$SERVIDOR" -u oauth2accesstoken --password-stdin <"$ESTADO/token"
    rm -f "$ESTADO/token"
    for nombre in $lista; do
        echo "== publica $(referencia "$nombre")"
        docker push "$(referencia "$nombre")"
    done
}

# principal valida las variables comunes y corre el paso pedido
principal() {
    : "${ETIQUETA:?falta ETIQUETA}"
    case $ETIQUETA in
        *[!0-9a-f]*)
            echo "ETIQUETA debe ser el SHA del commit en minúsculas: $ETIQUETA" >&2
            exit 2
            ;;
    esac
    if [ "${#ETIQUETA}" -ne 12 ]; then
        echo "ETIQUETA debe tener 12 caracteres: $ETIQUETA" >&2
        exit 2
    fi
    PUBLICAR=${PUBLICAR:-no}
    case $PUBLICAR in
        si) : "${REGISTRO_IMAGENES:?falta REGISTRO_IMAGENES}" ;;
        no) ;;
        *)
            echo "PUBLICAR debe ser si o no" >&2
            exit 2
            ;;
    esac
    case ${1:-} in
        revisar) revisar ;;
        construir) construir ;;
        token) token ;;
        publicar) publicar ;;
        *)
            echo "Uso: imagenes.sh revisar|construir|token|publicar" >&2
            exit 2
            ;;
    esac
}

principal "$@"
