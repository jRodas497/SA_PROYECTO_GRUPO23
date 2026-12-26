#!/usr/bin/env bash
# Pruebas de Ansible sin máquinas (T11): sintaxis de los playbooks, inventario de ejemplo y ansible-lint si está instalado.
# Uso: infra/ansible/probar.sh
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
cd "$DIR"
PLAYBOOKS=(sitio.yml registro.yml accesos.yml dependencias.yml borde.yml)
command -v ansible-playbook >/dev/null || { echo "Falta ansible-core (>= 2.15)" >&2; exit 2; }

echo "== Sintaxis"
ansible-playbook -i inventario.ejemplo.ini "${PLAYBOOKS[@]}" --syntax-check
echo "== Inventario"
ansible-inventory -i inventario.ejemplo.ini --graph
if command -v ansible-lint >/dev/null; then
    echo "== ansible-lint (perfil production)"
    ANSIBLE_INVENTORY=inventario.ejemplo.ini ansible-lint --profile production --offline "${PLAYBOOKS[@]}"
else
    echo "AVISO: ansible-lint no está instalado; se omite (pip install ansible-lint)" >&2
fi
