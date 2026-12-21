#!/usr/bin/env bash
# Pruebas de Terraform sin credenciales ni costo (T10): formato, validación y terraform test con el proveedor simulado.
# Uso: infra/terraform/probar.sh
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
command -v terraform >/dev/null || { echo "Falta terraform (>= 1.9)" >&2; exit 2; }

terraform -chdir="$DIR" fmt -check -recursive
for modulo in estado produccion; do
    echo "== $modulo"
    terraform -chdir="$DIR/$modulo" init -backend=false -input=false >/dev/null
    terraform -chdir="$DIR/$modulo" validate -no-color
    terraform -chdir="$DIR/$modulo" test -no-color
done
