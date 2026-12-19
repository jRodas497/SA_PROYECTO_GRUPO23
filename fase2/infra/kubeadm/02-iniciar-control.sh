#!/usr/bin/env bash
# Inicializa el nodo de control con kubeadm e instala Calico (T18). Se ejecuta como root solo en el nodo de control,
# después de 01-preparar-nodo.sh. Al final imprime el comando join para los workers.
# Uso: sudo IP_PUBLICA=<ip externa> infra/kubeadm/02-iniciar-control.sh
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=versiones.env
. "$DIR/versiones.env"

[ "$(id -u)" -eq 0 ] || { echo "Ejecutar como root (sudo)" >&2; exit 2; }
IP_PRIVADA=${IP_PRIVADA:-$(ip -4 route get 1.1.1.1 | awk '{for (i = 1; i < NF; i++) if ($i == "src") print $(i + 1)}')}
IP_PUBLICA=${IP_PUBLICA:?defina IP_PUBLICA, la IP externa del nodo de control}
export IP_PRIVADA IP_PUBLICA K8S_VERSION POD_CIDR SERVICE_CIDR

if [ -f /etc/kubernetes/admin.conf ]; then
    echo "Este nodo ya fue inicializado; no se repite kubeadm init" >&2
else
    echo "== kubeadm init ($K8S_VERSION, IP privada $IP_PRIVADA)"
    envsubst < "$DIR/kubeadm-config.yaml" > /root/kubeadm-config.yaml
    kubeadm config images pull --config /root/kubeadm-config.yaml
    kubeadm init --config /root/kubeadm-config.yaml --upload-certs
fi

# kubectl para root y para el usuario que llamó a sudo
export KUBECONFIG=/etc/kubernetes/admin.conf
if [ -n "${SUDO_USER:-}" ]; then
    casa=$(getent passwd "$SUDO_USER" | cut -d: -f6)
    install -d -m 700 -o "$SUDO_USER" -g "$SUDO_USER" "$casa/.kube"
    install -m 600 -o "$SUDO_USER" -g "$SUDO_USER" /etc/kubernetes/admin.conf "$casa/.kube/config"
fi

echo "== Calico $CALICO_VERSION (operador, VXLAN, pods en $POD_CIDR)"
base="https://raw.githubusercontent.com/projectcalico/calico/$CALICO_VERSION/manifests"
kubectl apply --server-side --force-conflicts -f "$base/operator-crds.yaml"
kubectl apply --server-side --force-conflicts -f "$base/tigera-operator.yaml"
kubectl -n tigera-operator rollout status deployment/tigera-operator --timeout=300s
kubectl wait --for=condition=Established crd/installations.operator.tigera.io --timeout=120s
envsubst < "$DIR/calico-instalacion.yaml" | kubectl apply -f -
echo "Esperando a que Calico quede disponible..."
for _ in $(seq 1 60); do
    disponible=$(kubectl get tigerastatus calico -o jsonpath='{.status.conditions[?(@.type=="Available")].status}' 2>/dev/null || true)
    if [ "$disponible" = True ]; then
        break
    fi
    sleep 10
done
kubectl get tigerastatus
kubectl get nodes -o wide

echo
echo "== Comando para unir cada worker (ejecutar como root en el worker, después de 01-preparar-nodo.sh):"
kubeadm token create --print-join-command --ttl 2h
