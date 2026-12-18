#!/bin/sh
# Despliega con Helm la etiqueta del commit, o devuelve cada release a la revisión que tenía antes (T15, ADR-013).
# Uso: ETIQUETA=<sha12> infra/jenkins/desplegar.sh subir
#      infra/jenkins/desplegar.sh volver
# Solo actualiza releases que ya existen: la primera instalación depende del corte de cada servicio y es manual.
set -eu
cd "$(dirname "$0")/../../charts"
REVISIONES=${REVISIONES:-/tmp/revisiones}

case "${1:-}" in
subir)
    : "${ETIQUETA:?falta ETIQUETA}"
    : >"$REVISIONES"
    # Primero los servicios a los que llama el monolito y al final la entrada
    for release in pagos inventario monolito fachada; do
        espacio=aplicacion
        set -- --set imagen.tag="$ETIQUETA"
        # La fachada usa la imagen oficial de Envoy, no una del commit
        [ "$release" = fachada ] && espacio=plataforma && set --
        revision=$(helm get metadata "$release" -n "$espacio" -o yaml | sed -n 's/^revision: //p')
        [ -n "$revision" ] || { echo "$release no está instalado en $espacio" >&2; exit 1; }
        echo "$release $espacio $revision" >>"$REVISIONES"
        echo "== $release (revisión actual: $revision)"
        helm dependency build "$release" >/dev/null
        # Toma los valores nuevos del chart y conserva los --set del release, que guardan el estado de los cortes
        helm upgrade "$release" "$release" -n "$espacio" --reset-then-reuse-values "$@" --wait --timeout 10m
    done
    ;;
volver)
    [ -s "$REVISIONES" ] || { echo "No hay nada que revertir"; exit 0; }
    fallas=0
    # En orden inverso; si uno falla, se intenta con los demás
    while read -r release espacio revision; do
        echo "== $release: vuelve a la revisión $revision"
        helm rollback "$release" "$revision" -n "$espacio" --wait --timeout 10m || fallas=1
    done <<LISTA
$(tac "$REVISIONES")
LISTA
    exit "$fallas"
    ;;
*)
    echo "Uso: $0 subir|volver" >&2
    exit 2
    ;;
esac
