#!/bin/sh
# Construye las imágenes de monolito, inventario y pagos con la etiqueta del commit (T12, ADR-013).
# En develop y main además las publica en el registro; en las demás ramas solo comprueba que se construyen.
# Uso: REGISTRO=ghcr.io/<cuenta> ETIQUETA=<sha12> [BRANCH_NAME=develop REGISTRO_USUARIO=... REGISTRO_TOKEN=...] \
#        infra/jenkins/construir-imagenes.sh
# Corre en el contenedor dind del agente; el contexto de las tres imágenes es la carpeta fase2.
set -eu
: "${REGISTRO:?falta REGISTRO}" "${ETIQUETA:?falta ETIQUETA}"
cd "$(dirname "$0")/../.."

salida=--load
case "${BRANCH_NAME:-}" in
    develop | main)
        salida=--push
        servidor=${REGISTRO%%/*}
        # El token llega por la entrada estándar: no queda en los argumentos ni en el registro del build
        printf '%s' "${REGISTRO_TOKEN:?falta REGISTRO_TOKEN}" |
            docker login "$servidor" -u "${REGISTRO_USUARIO:?falta REGISTRO_USUARIO}" --password-stdin
        trap 'docker logout "$servidor" >/dev/null' EXIT
        ;;
esac

for servicio in monolito inventario pagos; do
    archivo=servicios/$servicio/Dockerfile
    [ "$servicio" = monolito ] && archivo=monolito/Dockerfile
    imagen=$REGISTRO/ticketera-$servicio:$ETIQUETA
    echo "== $imagen ($salida)"
    docker buildx build --file "$archivo" --tag "$imagen" --build-arg VERSION="$ETIQUETA" \
        --label org.opencontainers.image.revision="${GIT_COMMIT:-$ETIQUETA}" \
        --label org.opencontainers.image.source=https://github.com/IsaacLoarca/SA_PROYECTO_GRUPO23 \
        "$salida" .
done
