#!/bin/sh
# desplegar.sh revisa los seis charts, los instala o actualiza en orden, prueba los servicios HTTP y vuelve atrás si algo falla
# Uso: ETIQUETA=<sha12> REGISTRO_IMAGENES=<prefijo> desplegar.sh revisar|subir|humo|volver
# shellcheck disable=SC1091
set -eu

# DIR es la carpeta de este script
DIR=$(cd "$(dirname "$0")" && pwd)
# RAIZ es la raíz del repositorio, desde donde se toman los charts
RAIZ=$(cd "$DIR/../../.." && pwd)
. "$DIR/carpeta-servicios.env"
# ESTADO guarda la revisión anterior de cada release que se tocó, para poder volver atrás
ESTADO=${ESTADO:-/tmp/despliegue}
# PLAZO es lo que espera helm a que cada release quede listo
PLAZO=${PLAZO:-10m}
# INTENTOS y ESPERA fijan los reintentos de la prueba de humo HTTP
INTENTOS=${INTENTOS:-12}
ESPERA=${ESPERA:-5}
# URL_WEB y URL_DETECTOR son las direcciones internas que prueba humo
URL_WEB=${URL_WEB:-http://cliente-web.aplicacion.svc.cluster.local:8080/}
URL_DETECTOR=${URL_DETECTOR:-http://detector.aplicacion.svc.cluster.local:8081/health/readiness}

# releases lista nombre, namespace, chart y si usa una imagen propia, en el orden de instalación
releases() {
    printf '%s %s %s %s\n' \
        pagos aplicacion "$CARPETA_SERVICIOS/charts/pagos" si \
        inventario aplicacion "$CARPETA_SERVICIOS/charts/inventario" si \
        monolito aplicacion "$CARPETA_SERVICIOS/charts/monolito" si \
        fachada plataforma "$CARPETA_SERVICIOS/charts/fachada" no \
        cliente-web aplicacion fase3/charts/cliente-web si \
        detector aplicacion fase3/charts/detector si
}

# requeridas valida la etiqueta y el registro que se pasan a los charts
requeridas() {
    : "${ETIQUETA:?falta ETIQUETA}" "${REGISTRO_IMAGENES:?falta REGISTRO_IMAGENES}"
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
}

# historial imprime el historial de un release en JSON, vacío si no está instalado; otro error de helm hace fallar
historial() {
    if salida=$(helm history "$1" -n "$2" --max 50 -o json 2>&1); then
        printf '%s\n' "$salida"
        return
    fi
    case $salida in
        *"not found"*) return ;;
    esac
    echo "No se pudo leer el historial de $1 en $2: $salida" >&2
    exit 1
}

# revision extrae de un historial la última revisión desplegada (deployed) o la última de todas (ultima), 0 si no hay
revision() {
    filtro='"status"[[:space:]]*:[[:space:]]*"deployed"'
    if [ "$2" = ultima ]; then
        filtro='"revision"'
    fi
    numero=$(printf '%s\n' "$1" | tr '{' '\n' | grep "$filtro" |
        sed -n 's/.*"revision"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p' | sort -n | tail -1)
    echo "${numero:-0}"
}

# revisar hace lint estricto y render de los seis charts con los valores de producción, sin clúster
revisar() {
    : "${ETIQUETA:?falta ETIQUETA}"
    REGISTRO_IMAGENES=${REGISTRO_IMAGENES:-us-central1-docker.pkg.dev/proyecto/repositorio}
    cd "$RAIZ"
    releases | while read -r nombre ns chart propia; do
        echo "== $nombre"
        set --
        if [ "$propia" = si ]; then
            set -- --set "imagen.registro=$REGISTRO_IMAGENES" --set "imagen.tag=$ETIQUETA"
        fi
        helm dependency build "$chart"
        helm lint --strict "$chart" -n "$ns" -f "$DIR/valores/$nombre.yaml" "$@"
        if [ -n "${SALIDA:-}" ]; then
            mkdir -p "$SALIDA"
            helm template "$nombre" "$chart" -n "$ns" -f "$DIR/valores/$nombre.yaml" "$@" --api-versions monitoring.coreos.com/v1 >"$SALIDA/$nombre.yaml"
        else
            helm template "$nombre" "$chart" -n "$ns" -f "$DIR/valores/$nombre.yaml" "$@" --api-versions monitoring.coreos.com/v1 >/dev/null
        fi
    done
}

# subir anota la revisión desplegada de cada release y lo instala o actualiza con helm upgrade --install
subir() {
    requeridas
    mkdir -p "$ESTADO"
    : >"$ESTADO/revisiones"
    cd "$RAIZ"
    releases | while read -r nombre ns chart propia; do
        lineas=$(historial "$nombre" "$ns")
        anterior=$(revision "$lineas" deployed)
        echo "$nombre $ns $anterior" >>"$ESTADO/revisiones"
        if [ "$anterior" = 0 ]; then
            echo "== $nombre en $ns: primera instalación"
        else
            echo "== $nombre en $ns: revisión desplegada $anterior"
        fi
        set --
        if [ "$propia" = si ]; then
            set -- --set "imagen.registro=$REGISTRO_IMAGENES" --set "imagen.tag=$ETIQUETA"
        fi
        helm dependency build "$chart"
        helm upgrade --install "$nombre" "$chart" -n "$ns" -f "$DIR/valores/$nombre.yaml" "$@" --wait --timeout "$PLAZO" --history-max 10
    done
}

# pedir repite un GET hasta recibir una respuesta correcta o agotar los intentos
pedir() {
    intento=1
    while ! curl -fsS --max-time 5 -o /dev/null "$2"; do
        if [ "$intento" -ge "$INTENTOS" ]; then
            echo "FALLA $1 después de $INTENTOS intentos ($2)"
            exit 1
        fi
        echo "      $1: intento $intento sin éxito, se repite en $ESPERA s"
        intento=$((intento + 1))
        sleep "$ESPERA"
    done
    echo "PASA  $1"
}

# humo prueba por HTTP los releases que no pasan por la fachada
humo() {
    pedir "El cliente web responde" "$URL_WEB"
    pedir "El detector está listo" "$URL_DETECTOR"
}

# volver regresa en orden inverso cada release tocado a su revisión anterior; una primera instalación queda instalada
volver() {
    if [ ! -s "$ESTADO/revisiones" ]; then
        echo "No hay releases tocados: no hay nada que volver atrás"
        return
    fi
    sed '1!G;h;$!d' "$ESTADO/revisiones" >"$ESTADO/inverso"
    fallas=0
    while read -r nombre ns anterior; do
        if [ "$anterior" = 0 ]; then
            echo "== $nombre: primera instalación, no hay revisión anterior. Queda instalado y no se desinstala"
            continue
        fi
        if ! lineas=$(historial "$nombre" "$ns"); then
            fallas=1
            continue
        fi
        actual=$(revision "$lineas" ultima)
        if [ "$actual" = "$anterior" ]; then
            echo "== $nombre: sigue en la revisión $anterior, no cambió"
            continue
        fi
        echo "== $nombre: vuelve de la revisión $actual a la $anterior"
        if ! helm rollback "$nombre" "$anterior" -n "$ns" --wait --timeout "$PLAZO"; then
            echo "FALLA la vuelta atrás de $nombre: revisar a mano con helm history $nombre -n $ns" >&2
            fallas=1
        fi
    done <"$ESTADO/inverso"
    return "$fallas"
}

# principal corre el paso pedido
principal() {
    case ${1:-} in
        revisar) revisar ;;
        subir) subir ;;
        humo) humo ;;
        volver) volver ;;
        *)
            echo "Uso: desplegar.sh revisar|subir|humo|volver" >&2
            exit 2
            ;;
    esac
}

principal "$@"
