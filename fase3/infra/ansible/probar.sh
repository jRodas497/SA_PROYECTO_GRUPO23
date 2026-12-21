#!/usr/bin/env bash
# Pruebas de Ansible sin máquinas (T11): sintaxis del playbook, inventario de ejemplo y ansible-lint si está instalado.
# Uso: infra/ansible/probar.sh
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
cd "$DIR"
command -v ansible-playbook >/dev/null || { echo "Falta ansible-core (>= 2.15)" >&2; exit 2; }

echo "== Sintaxis"
ansible-playbook -i inventario.ejemplo.ini sitio.yml --syntax-check
echo "== Inventario"
ansible-inventory -i inventario.ejemplo.ini --graph
if command -v ansible-lint >/dev/null; then
    echo "== ansible-lint (perfil production)"
    ANSIBLE_INVENTORY=inventario.ejemplo.ini ansible-lint --profile production --offline sitio.yml
else
    echo "AVISO: ansible-lint no está instalado; se omite (pip install ansible-lint)" >&2
fi
