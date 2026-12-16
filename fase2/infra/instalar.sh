#!/usr/bin/env bash
# Instala la plataforma completa sobre un clúster kubeadm ya unido (T18-T23), en orden de dependencias.
# Cada paso es idempotente: si uno falla, se corrige y se vuelve a ejecutar todo.
# Uso: URL_PUBLICA_KEYCLOAK=http://<IP pública de un nodo>:30180 infra/instalar.sh [paso...]
#   Pasos: complementos secretos direcciones datos kafka plataforma observabilidad fachada (por defecto, todos)
# Requiere: kubectl con permisos de administrador y helm 4 en la máquina que lo ejecuta.
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
FASE=$(cd "$DIR/.." && pwd)
PASOS=("$@")
[ ${#PASOS[@]} -gt 0 ] || PASOS=(complementos secretos direcciones datos kafka plataforma observabilidad fachada)

command -v kubectl >/dev/null || { echo "Falta kubectl" >&2; exit 2; }
command -v helm >/dev/null || { echo "Falta helm" >&2; exit 2; }

paso() { printf '\n========== %s ==========\n' "$1"; }

for p in "${PASOS[@]}"; do
    case "$p" in
        complementos)
            paso "Complementos del clúster: nodo de datos, local-path, metrics-server, namespaces y RBAC"
            "$DIR/kubeadm/03-complementos.sh"
            ;;
        secretos)
            paso "Secrets (sin valores en Git)"
            "$DIR/secretos/crear-secretos.sh"
            ;;
        direcciones)
            paso "ConfigMaps de direcciones de la plataforma"
            "$DIR/k8s/direcciones.sh"
            ;;
        datos)
            paso "PostgreSQL y Redis"
            # El Job no admite cambios: se reemplaza en cada instalación (es idempotente)
            kubectl -n datos delete job postgres-bases --ignore-not-found
            kubectl apply -k "$DIR/datos"
            kubectl -n datos rollout status statefulset/postgres --timeout=600s
            kubectl -n datos rollout status statefulset/redis --timeout=300s
            kubectl -n datos wait job/postgres-bases --for=condition=Complete --timeout=300s
            kubectl -n datos logs job/postgres-bases
            ;;
        kafka)
            paso "Strimzi y Kafka KRaft"
            "$DIR/strimzi/instalar.sh"
            ;;
        plataforma)
            paso "Schema Registry, esquemas Avro y Keycloak"
            "$DIR/plataforma/instalar.sh"
            ;;
        observabilidad)
            paso "Prometheus y Grafana"
            "$DIR/observabilidad/instalar.sh"
            ;;
        fachada)
            paso "Fachada Envoy"
            helm dependency build "$FASE/charts/fachada"
            helm upgrade --install fachada "$FASE/charts/fachada" -n plataforma --wait --timeout 5m
            ;;
        *)
            echo "Paso desconocido: $p" >&2
            exit 2
            ;;
    esac
done

paso "Listo. Verificación: infra/verificar-plataforma.sh"
