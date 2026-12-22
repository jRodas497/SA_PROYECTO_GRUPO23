#!/usr/bin/env bash
# Pruebas sin clúster de las dependencias (T13): manifiestos renderizados con kustomize, secretos.sh con un kubectl
# falso, shellcheck y, si hay helm, render de los dos operadores con los valores del repo (descarga los charts).
# Uso: infra/dependencias/probar.sh
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
command -v python3 >/dev/null || { echo "Falta python3" >&2; exit 2; }
command -v kubectl >/dev/null || { echo "Falta kubectl (trae kustomize)" >&2; exit 2; }

echo "== Pruebas unitarias"
python3 -I -B -m unittest discover -s "$DIR/pruebas" -v

if command -v shellcheck >/dev/null; then
    echo "== shellcheck"
    shellcheck "$DIR/secretos.sh" "$DIR/probar.sh"
else
    echo "AVISO: shellcheck no está instalado; se omite" >&2
fi

if command -v helm >/dev/null; then
    echo "== Render de los operadores"
    helm template strimzi oci://quay.io/strimzi-helm/strimzi-kafka-operator --version 1.4.0 -n plataforma \
        -f "$DIR/strimzi-valores.yaml" >/dev/null
    helm template cnpg cloudnative-pg --repo https://cloudnative-pg.github.io/charts --version 0.30.0 -n cnpg-system \
        -f "$DIR/cnpg-valores.yaml" >/dev/null
    echo "Los dos charts aceptan los valores"
else
    echo "AVISO: helm no está instalado; se omite el render de los operadores" >&2
fi
