#!/usr/bin/env bash
# probar.sh corre sin clúster las pruebas de los scripts del stack: Python con kubectl y helm falsos, bash -n y shellcheck
# Uso: fase3/infra/observabilidad/probar.sh
set -euo pipefail

# DIR es la carpeta de este script
DIR=$(cd "$(dirname "$0")" && pwd)

# requisitos comprueba que estén python3 y PyYAML
requisitos() {
    command -v python3 >/dev/null || { echo "Falta python3" >&2; exit 2; }
    python3 -I -c 'import yaml' 2>/dev/null || { echo "Falta PyYAML para python3" >&2; exit 2; }
}

# sintaxis revisa cada script de la carpeta y de sus subcarpetas con bash -n
sintaxis() {
    local script
    echo "== Sintaxis"
    while IFS= read -r script; do
        bash -n "$script"
        echo "ok    ${script#"$DIR"/}"
    done < <(find "$DIR" -name '*.sh' | sort)
}

# unitarias corre las pruebas de Python de la carpeta pruebas
unitarias() {
    echo "== Pruebas unitarias"
    python3 -I -B -m unittest discover -s "$DIR/pruebas" -v
}

# estilo corre shellcheck si está instalado; si no, avisa
estilo() {
    if command -v shellcheck >/dev/null; then
        echo "== shellcheck"
        find "$DIR" -name '*.sh' -print0 | xargs -0 shellcheck -x
    else
        echo "AVISO: shellcheck no está instalado; se omite" >&2
    fi
}

requisitos
sintaxis
unitarias
estilo
echo "Todo pasó"
