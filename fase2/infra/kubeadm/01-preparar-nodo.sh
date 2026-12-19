#!/usr/bin/env bash
# Prepara un nodo Ubuntu 24.04 para kubeadm (T18): sin swap, módulos y sysctl, containerd con cgroup systemd,
# kubelet, kubeadm y kubectl en la versión fijada. Se ejecuta como root en los tres nodos, antes de init o join.
# Uso: sudo infra/kubeadm/01-preparar-nodo.sh
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=versiones.env
. "$DIR/versiones.env"

[ "$(id -u)" -eq 0 ] || { echo "Ejecutar como root (sudo)" >&2; exit 2; }
. /etc/os-release
[ "${ID:-}" = ubuntu ] || echo "AVISO: probado para Ubuntu; este nodo es ${PRETTY_NAME:-desconocido}" >&2

echo "== Swap apagado (kubelet no arranca con swap)"
swapoff -a
sed -ri '/\sswap\s/ s/^([^#])/#\1/' /etc/fstab

echo "== Módulos del kernel y sysctl de red"
cat > /etc/modules-load.d/kubernetes.conf <<'EOF'
overlay
br_netfilter
EOF
modprobe overlay
modprobe br_netfilter
cat > /etc/sysctl.d/99-kubernetes.conf <<'EOF'
net.bridge.bridge-nf-call-iptables  = 1
net.bridge.bridge-nf-call-ip6tables = 1
net.ipv4.ip_forward                 = 1
EOF
sysctl --system >/dev/null

echo "== containerd con cgroup systemd"
apt-get update -q
apt-get install -y -q containerd apt-transport-https ca-certificates curl gpg gettext-base
mkdir -p /etc/containerd
containerd config default > /etc/containerd/config.toml
sed -i 's/SystemdCgroup = false/SystemdCgroup = true/' /etc/containerd/config.toml
grep -q 'SystemdCgroup = true' /etc/containerd/config.toml || { echo "No se pudo activar SystemdCgroup" >&2; exit 1; }
systemctl restart containerd
systemctl enable containerd >/dev/null

echo "== Repositorio de Kubernetes $K8S_REPO_MENOR"
install -d -m 755 /etc/apt/keyrings
curl -fsSL "https://pkgs.k8s.io/core:/stable:/$K8S_REPO_MENOR/deb/Release.key" \
    | gpg --dearmor --yes -o /etc/apt/keyrings/kubernetes-apt-keyring.gpg
echo "deb [signed-by=/etc/apt/keyrings/kubernetes-apt-keyring.gpg] https://pkgs.k8s.io/core:/stable:/$K8S_REPO_MENOR/deb/ /" \
    > /etc/apt/sources.list.d/kubernetes.list
apt-get update -q

paquete=$(apt-cache madison kubeadm | awk '{print $3}' | grep "^${K8S_VERSION#v}-" | head -1)
[ -n "$paquete" ] || { echo "No hay paquete kubeadm $K8S_VERSION en el repositorio" >&2; exit 1; }
apt-mark unhold kubelet kubeadm kubectl >/dev/null 2>&1 || true
apt-get install -y -q "kubelet=$paquete" "kubeadm=$paquete" "kubectl=$paquete"
# Una actualización automática no cambia la versión del clúster
apt-mark hold kubelet kubeadm kubectl
systemctl enable kubelet >/dev/null

echo "== Listo: $(kubeadm version -o short), $(containerd --version | awk '{print $3}')"
echo "Siguiente paso: 02-iniciar-control.sh en el nodo de control, o el comando kubeadm join en los workers"
