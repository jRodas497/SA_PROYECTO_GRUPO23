#!/usr/bin/env bash
# Pruebas sin clúster ni GCP del script de evidencia del ensayo (T15), con programas falsos, y shellcheck si está.
# Uso: infra/ensayo/probar.sh
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
command -v python3 >/dev/null || { echo "Falta python3" >&2; exit 2; }

echo "== Pruebas unitarias"
python3 -I -B -m unittest discover -s "$DIR/pruebas" -v

echo "== Sintaxis de bash"
bash -n "$DIR/evidencia.sh"

if command -v shellcheck >/dev/null; then
    echo "== shellcheck"
    shellcheck "$DIR/evidencia.sh" "$DIR/probar.sh"
else
    echo "AVISO: shellcheck no está instalado; se omite" >&2
fi
