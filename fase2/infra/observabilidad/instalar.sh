#!/usr/bin/env bash
# Instala Prometheus, Grafana, kube-state-metrics y node-exporter (T23), el PodMonitor de Kafka y los dashboards (T14).
# Requiere: namespace observabilidad, Secret grafana-admin y un nodo etiquetado ticketera.io/datos=si.
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
VERSION_CHART=${VERSION_KUBE_PROMETHEUS_STACK:-96.2.2}

helm upgrade --install monitoreo oci://ghcr.io/prometheus-community/charts/kube-prometheus-stack \
    --version "$VERSION_CHART" -n observabilidad \
    -f "$DIR/valores-kube-prometheus-stack.yaml" --wait --timeout 10m

kubectl apply -f "$DIR/podmonitor-kafka.yaml"
kubectl apply -k "$DIR/dashboards"

echo "Grafana:    kubectl -n observabilidad port-forward svc/monitoreo-grafana 3000:80"
echo "Prometheus: kubectl -n observabilidad port-forward svc/monitoreo-kube-prometheus-prometheus 9090:9090"
