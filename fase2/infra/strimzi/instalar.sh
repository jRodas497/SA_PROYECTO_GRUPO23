#!/usr/bin/env bash
# Instala el operador Strimzi 1.4.0, el clúster Kafka KRaft y los tópicos de la Fase 1 (T20).
# Requiere: namespace plataforma, StorageClass local-path y tres nodos que puedan alojar un broker cada uno.
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
VERSION_STRIMZI=${VERSION_STRIMZI:-1.4.0}

# El operador vigila solo su namespace; corre en el nodo de datos para no competir con las aplicaciones
helm upgrade --install strimzi oci://quay.io/strimzi-helm/strimzi-kafka-operator \
    --version "$VERSION_STRIMZI" -n plataforma \
    --set resources.requests.cpu=100m --set resources.requests.memory=384Mi \
    --set resources.limits.cpu=500m --set resources.limits.memory=384Mi \
    --set-string 'nodeSelector.ticketera\.io/datos=si' \
    --set 'tolerations[0].key=node-role.kubernetes.io/control-plane' \
    --set 'tolerations[0].operator=Exists' --set 'tolerations[0].effect=NoSchedule' \
    --wait --timeout 5m

kubectl apply -f "$DIR/kafka.yaml"
echo "Esperando a que Kafka esté Ready (hasta 15 minutos la primera vez)..."
kubectl -n plataforma wait kafka/ticketera --for=condition=Ready --timeout=900s

kubectl apply -f "$DIR/topicos.yaml"
kubectl -n plataforma wait kafkatopic --all --for=condition=Ready --timeout=300s
kubectl -n plataforma get kafka,kafkanodepool,kafkatopic
