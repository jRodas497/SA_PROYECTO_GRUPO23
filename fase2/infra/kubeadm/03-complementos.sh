#!/usr/bin/env bash
# Complementos del clúster (T18) desde cualquier máquina con kubectl de administrador, con los tres nodos unidos:
# etiqueta del nodo de datos, almacenamiento local-path, metrics-server (fuente del HPA), namespaces por capa y RBAC de Jenkins.
# Uso: NODO_DATOS=<nombre del nodo> infra/kubeadm/03-complementos.sh   (por defecto, el nodo de control)
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
FASE=$(cd "$DIR/../.." && pwd)
# shellcheck source=versiones.env
. "$DIR/versiones.env"

listos=$(kubectl get nodes --no-headers | awk '$2 == "Ready"' | wc -l)
[ "$listos" -ge 3 ] || { echo "Hay $listos nodos Ready; se necesitan el de control y dos workers" >&2; exit 1; }

echo "== Nodo de datos (PostgreSQL, Redis, Prometheus y el operador Strimzi)"
NODO_DATOS=${NODO_DATOS:-$(kubectl get nodes -l node-role.kubernetes.io/control-plane -o jsonpath='{.items[0].metadata.name}')}
kubectl label node "$NODO_DATOS" ticketera.io/datos=si --overwrite
# Los workers llevan su rol visible en kubectl get nodes
for nodo in $(kubectl get nodes -l '!node-role.kubernetes.io/control-plane' -o name); do
    kubectl label "$nodo" node-role.kubernetes.io/worker= --overwrite >/dev/null
done

echo "== local-path $LOCAL_PATH_VERSION como StorageClass por defecto"
kubectl apply -f "https://raw.githubusercontent.com/rancher/local-path-provisioner/$LOCAL_PATH_VERSION/deploy/local-path-storage.yaml"
kubectl patch storageclass local-path \
    -p '{"metadata":{"annotations":{"storageclass.kubernetes.io/is-default-class":"true"}}}'
# El pod auxiliar que crea cada carpeta debe poder correr en el nodo de control, donde viven los volúmenes de datos.
# Se conserva lo que trae el manifiesto original (prioridad, tolerancia a disk-pressure, imagen) y se agrega esa tolerancia
kubectl -n local-path-storage patch configmap local-path-config --type merge \
    -p '{"data":{"helperPod.yaml":"apiVersion: v1\nkind: Pod\nmetadata:\n  name: helper-pod\nspec:\n  priorityClassName: system-node-critical\n  tolerations:\n    - key: node.kubernetes.io/disk-pressure\n      operator: Exists\n      effect: NoSchedule\n    - key: node-role.kubernetes.io/control-plane\n      operator: Exists\n      effect: NoSchedule\n  containers:\n  - name: helper-pod\n    image: docker.io/library/busybox\n    imagePullPolicy: IfNotPresent\n"}}'
kubectl -n local-path-storage rollout status deployment/local-path-provisioner --timeout=180s

echo "== metrics-server $METRICS_SERVER_VERSION"
kubectl apply -f "https://github.com/kubernetes-sigs/metrics-server/releases/download/$METRICS_SERVER_VERSION/components.yaml"
# kubeadm firma los certificados del kubelet consigo mismo: metrics-server no puede verificarlos (límite documentado en el README)
argumentos=$(kubectl -n kube-system get deployment metrics-server -o jsonpath='{.spec.template.spec.containers[0].args}')
if [[ "$argumentos" != *kubelet-insecure-tls* ]]; then
    kubectl -n kube-system patch deployment metrics-server --type json \
        -p '[{"op":"add","path":"/spec/template/spec/containers/0/args/-","value":"--kubelet-insecure-tls"}]'
fi
kubectl -n kube-system rollout status deployment/metrics-server --timeout=180s

echo "== Namespaces por capa y RBAC de los agentes de Jenkins"
kubectl apply -f "$FASE/infra/k8s/namespaces.yaml"
kubectl apply -f "$FASE/infra/k8s/rbac-jenkins.yaml"

kubectl get nodes -L ticketera.io/datos
kubectl get storageclass
