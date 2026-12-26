#!/usr/bin/env bash
# Secrets de la Fase 3 (T13) sin escribir valores en Git, en la consola ni en la línea de comandos.
# 1. Los de la Fase 2, con su propio script (fase2/infra/secretos/crear-secretos.sh): crea solo los que faltan y
#    genera al azar lo que no venga en su archivo .env.
# 2. La contraseña del rol mlflow, nueva en la Fase 3: la misma en datos (CloudNativePG crea el rol con ella) y en
#    plataforma (la usa MLflow). Un Secret existente no se toca.
# Uso: secretos.sh <ruta de crear-secretos.sh de la Fase 2>   (el rol dependencias lo corre en el control)
set -euo pipefail

FASE2=${1:?indique la ruta de crear-secretos.sh de la Fase 2}

bash "$FASE2"

aleatoria() { head -c 24 /dev/urandom | base64 | tr -d '/+=' | head -c 28; }
b64() { printf '%s' "$1" | base64 -w0; }
# Contraseña de un Secret mlflow-bd existente, o vacío
leer() { kubectl -n "$1" get secret mlflow-bd -o 'jsonpath={.data.password}' 2>/dev/null | base64 -d 2>/dev/null || true; }

echo "Secrets de MLflow"
CLAVE=$(leer datos)
[ -n "$CLAVE" ] || CLAVE=$(leer plataforma)
[ -n "$CLAVE" ] || CLAVE=$(aleatoria)

# Formato basic-auth, el que pide CloudNativePG. cnpg.io/reload hace que el operador aplique un cambio de contraseña
for ns in datos plataforma; do
    if kubectl -n "$ns" get secret mlflow-bd >/dev/null 2>&1; then
        echo "  $ns/mlflow-bd ya existe: se conserva"
        continue
    fi
    {
        printf 'apiVersion: v1\nkind: Secret\nmetadata:\n  name: mlflow-bd\n  namespace: %s\n' "$ns"
        printf '  labels:\n    app.kubernetes.io/part-of: ticketera\n    cnpg.io/reload: "true"\n'
        printf 'type: kubernetes.io/basic-auth\ndata:\n'
        printf '  username: %s\n  password: %s\n' "$(b64 mlflow)" "$(b64 "$CLAVE")"
    } | kubectl apply -f - >/dev/null
    echo "  $ns/mlflow-bd aplicado"
done
