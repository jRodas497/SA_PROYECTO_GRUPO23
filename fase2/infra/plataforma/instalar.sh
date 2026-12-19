#!/usr/bin/env bash
# Instala Schema Registry, registra los esquemas Avro de la Fase 1 e instala Keycloak con el realm de la Fase 1 (T21).
# Requiere: Kafka Ready (infra/strimzi/instalar.sh), la base keycloak (Job postgres-bases),
# los Secrets de plataforma y el ConfigMap keycloak-publico (infra/k8s/direcciones.sh).
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
FASE=$(cd "$DIR/../.." && pwd)

# Los ConfigMaps salen de los archivos de la Fase 1: una sola fuente para Compose y Kubernetes
kubectl -n plataforma create configmap registro-script \
    --from-file=registrar_esquemas.py="$FASE/infra/schema-registry/registrar_esquemas.py" \
    --dry-run=client -o yaml | kubectl apply -f -
kubectl -n plataforma create configmap esquemas-avro --from-file="$FASE/avro" \
    --dry-run=client -o yaml | kubectl apply -f -
kubectl -n plataforma create configmap keycloak-realm \
    --from-file=ticketera-realm.json="$FASE/keycloak/import/ticketera-realm.json" \
    --dry-run=client -o yaml | kubectl apply -f -

kubectl apply -f "$DIR/schema-registry.yaml"
kubectl -n plataforma rollout status deployment/schema-registry --timeout=300s

# Un Job no se puede modificar: se reemplaza para volver a registrar
kubectl -n plataforma delete job registrar-esquemas --ignore-not-found
kubectl apply -f "$DIR/registrar-esquemas.yaml"
kubectl -n plataforma wait job/registrar-esquemas --for=condition=Complete --timeout=300s
kubectl -n plataforma logs job/registrar-esquemas

# Primera instalación con una réplica: así una sola importa el realm; después se sube a dos
if ! kubectl -n plataforma get deployment keycloak >/dev/null 2>&1; then
    sed 's/^  replicas: 2$/  replicas: 1/' "$DIR/keycloak.yaml" | kubectl apply -f -
    kubectl -n plataforma rollout status deployment/keycloak --timeout=600s
fi
kubectl apply -f "$DIR/keycloak.yaml"
kubectl -n plataforma rollout status deployment/keycloak --timeout=600s
