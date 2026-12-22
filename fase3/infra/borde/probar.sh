#!/usr/bin/env bash
# Pruebas sin clúster del borde (T14): respaldo del certificado, shellcheck y, si hay helm, render de los dos charts
# con los valores del repo (descarga los charts de sus repositorios oficiales).
# Uso: infra/borde/probar.sh
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
command -v python3 >/dev/null || { echo "Falta python3" >&2; exit 2; }

echo "== Pruebas unitarias"
python3 -I -B -m unittest discover -s "$DIR/pruebas" -v

if command -v shellcheck >/dev/null; then
    echo "== shellcheck"
    shellcheck "$DIR/respaldo-tls.sh" "$DIR/probar.sh"
else
    echo "AVISO: shellcheck no está instalado; se omite" >&2
fi

if command -v helm >/dev/null; then
    echo "== Render de los charts"
    helm template traefik traefik --repo https://traefik.github.io/charts --version 43.3.1 -n borde \
        -f "$DIR/traefik-valores.yaml" --set providers.kubernetesIngress.ingressEndpoint.ip=203.0.113.30 >/dev/null
    helm template cert-manager cert-manager --repo https://charts.jetstack.io --version v1.21.4 -n cert-manager \
        -f "$DIR/cert-manager-valores.yaml" >/dev/null
    echo "Los dos charts aceptan los valores"
else
    echo "AVISO: helm no está instalado; se omite el render de los charts" >&2
fi
