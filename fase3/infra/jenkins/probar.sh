#!/usr/bin/env bash
# probar.sh corre sin nube ni clúster las pruebas de los scripts de entrega: Python con docker, curl y helm falsos, bash -n y shellcheck
# Uso: fase3/infra/jenkins/probar.sh
set -euo pipefail

# DIR es la carpeta de este script
DIR=$(cd "$(dirname "$0")" && pwd)

# requisitos comprueba que estén las herramientas que no se pueden omitir
requisitos() {
    command -v python3 >/dev/null || { echo "Falta python3" >&2; exit 2; }
}

# sintaxis revisa cada script con bash -n, y con sh -n los que usan /bin/sh
sintaxis() {
    local script
    echo "== Sintaxis"
    for script in "$DIR"/*.sh; do
        bash -n "$script"
        if head -1 "$script" | grep -qx '#!/bin/sh'; then
            sh -n "$script"
        fi
        echo "ok    ${script#"$DIR"/}"
    done
}

# unitarias corre las pruebas de Python de la carpeta pruebas
unitarias() {
    echo "== Pruebas unitarias"
    python3 -I -B -m unittest discover -s "$DIR/pruebas" -v
}

# estilo corre shellcheck si está instalado; en el agente no viene y se avisa
estilo() {
    if command -v shellcheck >/dev/null; then
        echo "== shellcheck"
        shellcheck -x "$DIR"/*.sh
    else
        echo "AVISO: shellcheck no está instalado; se omite" >&2
    fi
}

requisitos
sintaxis
unitarias
estilo
echo "Todo pasó"
