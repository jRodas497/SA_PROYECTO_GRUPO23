#!/usr/bin/env bash
# Verifica el clúster kubeadm (T18) y guarda la salida como evidencia: nodos Ready, versiones, runtime, CNI,
# DNS dentro de un pod, StorageClass con un PVC real, metrics-server, capacidad por nodo y NetworkPolicy aplicada.
# Uso: infra/kubeadm/verificar-cluster.sh       Códigos de salida: 0 pasa, 1 falla.
set -uo pipefail

FASE=$(cd "$(dirname "$0")/../.." && pwd)
CORRIDA="cluster-$(date -u +%Y%m%dT%H%M%SZ)"
EVIDENCIA=${EVIDENCIA:-$FASE/docs/evidencias/plataforma/$CORRIDA.txt}
NS=verificacion-cluster
FALLAS=0
mkdir -p "$(dirname "$EVIDENCIA")"
exec > >(tee "$EVIDENCIA") 2>&1

esperar() {
    if [ "$2" = "$3" ]; then echo "PASA  $1: $2"; else echo "FALLA $1: obtenido '$2', esperado '$3'"; FALLAS=$((FALLAS + 1)); fi
}
limpiar() { kubectl delete namespace "$NS" --ignore-not-found --wait=false >/dev/null 2>&1; }
trap limpiar EXIT

echo "Verificación del clúster $CORRIDA ($(date -u +%FT%TZ))"
echo
echo "== Nodos"
kubectl get nodes -o wide -L ticketera.io/datos
total=$(kubectl get nodes --no-headers | wc -l)
listos=$(kubectl get nodes --no-headers | awk '$2 == "Ready"' | wc -l)
control=$(kubectl get nodes -l node-role.kubernetes.io/control-plane --no-headers | wc -l)
esperar "Todos los nodos Ready" "$listos" "$total"
esperar "Un nodo de control" "$control" "1"
esperar "Al menos dos workers" "$([ $((total - control)) -ge 2 ] && echo si || echo no)" "si"
esperar "Un nodo de datos etiquetado" "$(kubectl get nodes -l ticketera.io/datos=si --no-headers | wc -l)" "1"
esperar "Misma versión de kubelet en todos los nodos" \
    "$(kubectl get nodes -o jsonpath='{range .items[*]}{.status.nodeInfo.kubeletVersion}{"\n"}{end}' | sort -u | wc -l)" "1"

echo
echo "== Capacidad asignable y requests actuales por nodo"
for nodo in $(kubectl get nodes -o name); do
    echo "-- ${nodo#node/}"
    kubectl describe "$nodo" | sed -n '/^Allocatable:/,/^System Info:/p' | grep -E '^\s+(cpu|memory|pods):' | sed 's/^/   asignable /'
    kubectl describe "$nodo" | sed -n '/^Allocated resources:/,/^Events:/p' | grep -E '^\s+(cpu|memory)\s' | sed 's/^/   pedido    /'
done

echo
echo "== Sistema"
kubectl get pods -n kube-system -o wide
esperar "CoreDNS listo" "$(kubectl -n kube-system get deployment coredns -o jsonpath='{.status.readyReplicas}')" "2"
esperar "Calico disponible" \
    "$(kubectl get tigerastatus calico -o jsonpath='{.status.conditions[?(@.type=="Available")].status}' 2>/dev/null)" "True"
esperar "StorageClass por defecto local-path" \
    "$(kubectl get storageclass local-path -o jsonpath='{.metadata.annotations.storageclass\.kubernetes\.io/is-default-class}')" "true"

echo
echo "== DNS, almacenamiento y NetworkPolicy desde pods"
kubectl create namespace "$NS" >/dev/null
kubectl -n "$NS" apply -f - >/dev/null <<'EOF'
apiVersion: v1
kind: PersistentVolumeClaim
metadata: { name: prueba }
spec:
  accessModes: ["ReadWriteOnce"]
  resources: { requests: { storage: 64Mi } }
---
apiVersion: v1
kind: Pod
metadata: { name: prueba, labels: { app: prueba } }
spec:
  securityContext: { runAsNonRoot: true, runAsUser: 65532, fsGroup: 65532, seccompProfile: { type: RuntimeDefault } }
  containers:
    - name: prueba
      image: busybox:1.37
      command: ["sh", "-c", "echo persistente > /datos/archivo && sleep 600"]
      securityContext: { allowPrivilegeEscalation: false, capabilities: { drop: ["ALL"] } }
      volumeMounts: [{ name: datos, mountPath: /datos }]
  volumes: [{ name: datos, persistentVolumeClaim: { claimName: prueba } }]
---
apiVersion: v1
kind: Service
metadata: { name: prueba }
spec:
  selector: { app: prueba }
  ports: [{ port: 8080 }]
EOF
kubectl -n "$NS" wait pod/prueba --for=condition=Ready --timeout=180s >/dev/null
esperar "PVC Bound" "$(kubectl -n "$NS" get pvc prueba -o jsonpath='{.status.phase}')" "Bound"
esperar "Escritura en el volumen" "$(kubectl -n "$NS" exec prueba -- cat /datos/archivo)" "persistente"
esperar "DNS de servicios del clúster" \
    "$(kubectl -n "$NS" exec prueba -- nslookup kubernetes.default.svc.cluster.local >/dev/null 2>&1 && echo ok || echo error)" "ok"
esperar "DNS externo" "$(kubectl -n "$NS" exec prueba -- nslookup pkgs.k8s.io >/dev/null 2>&1 && echo ok || echo error)" "ok"
# Un pod en otro nodo alcanza al de prueba por la red de pods (VXLAN entre nodos)
ip_prueba=$(kubectl -n "$NS" get pod prueba -o jsonpath='{.status.podIP}')
nodo_prueba=$(kubectl -n "$NS" get pod prueba -o jsonpath='{.spec.nodeName}')
otro=$(kubectl get nodes -o name | grep -v "node/$nodo_prueba$" | head -1)
kubectl -n "$NS" run ping --image=busybox:1.37 --restart=Never \
    --overrides="{\"spec\":{\"nodeName\":\"${otro#node/}\",\"tolerations\":[{\"operator\":\"Exists\"}]}}" \
    -- ping -c 3 -W 2 "$ip_prueba" >/dev/null
kubectl -n "$NS" wait pod/ping --for=jsonpath='{.status.phase}'=Succeeded --timeout=60s >/dev/null 2>&1
esperar "Red de pods entre nodos ($nodo_prueba <- ${otro#node/})" "$(kubectl -n "$NS" get pod ping -o jsonpath='{.status.phase}')" "Succeeded"
kubectl -n "$NS" apply -f - >/dev/null <<'EOF'
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata: { name: negar-todo }
spec:
  podSelector: { matchLabels: { app: prueba } }
  policyTypes: ["Ingress"]
EOF
sleep 5
kubectl -n "$NS" run ping2 --image=busybox:1.37 --restart=Never -- ping -c 3 -W 2 "$ip_prueba" >/dev/null
kubectl -n "$NS" wait pod/ping2 --for=jsonpath='{.status.phase}'=Failed --timeout=60s >/dev/null 2>&1
esperar "NetworkPolicy bloquea el tráfico" "$(kubectl -n "$NS" get pod ping2 -o jsonpath='{.status.phase}')" "Failed"

echo
echo "== metrics-server (fuente del HPA)"
kubectl top nodes
esperar "Métricas de recursos disponibles" "$(kubectl top nodes >/dev/null 2>&1 && echo ok || echo error)" "ok"

echo
if [ "$FALLAS" -eq 0 ]; then echo "RESULTADO: PASA"; exit 0; fi
echo "RESULTADO: FALLA ($FALLAS comprobaciones)"
exit 1
