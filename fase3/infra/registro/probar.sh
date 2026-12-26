#!/usr/bin/env bash
# Pruebas sin GCP de los scripts de acceso al registro (T12): token de Jenkins y plugin de credenciales del kubelet.
# STS, IAM Credentials y el servidor de metadatos son servidores falsos en 127.0.0.1.
# Uso: infra/registro/probar.sh
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
command -v python3 >/dev/null || { echo "Falta python3" >&2; exit 2; }
command -v curl >/dev/null || { echo "Falta curl (lo usa token-registro.sh)" >&2; exit 2; }

echo "== Pruebas unitarias"
python3 -I -B -m unittest discover -s "$DIR/pruebas" -v
if command -v shellcheck >/dev/null; then
    echo "== shellcheck"
    shellcheck "$DIR/token-registro.sh" "$DIR/probar.sh"
else
    echo "AVISO: shellcheck no está instalado; se omite" >&2
fi
