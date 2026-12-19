# Clúster kubeadm (T18)

Clúster de la Fase 2: un nodo de control y dos workers instalados con kubeadm sobre máquinas creadas a mano. No se usa Terraform (llega en la Fase 3) ni kind, minikube o K3s.

## Versiones fijadas

Están en [`versiones.env`](versiones.env) y se verificaron contra las publicaciones oficiales el 15/12/2026.

| Componente | Versión |
|---|---|
| Kubernetes (kubeadm, kubelet, kubectl) | v1.36.8 |
| Runtime | containerd del repositorio de Ubuntu 24.04, cgroup `systemd` |
| CNI | Calico v3.33.1 con el operador, VXLAN, pods en `10.32.0.0/16` |
| Almacenamiento | local-path-provisioner v0.0.39 |
| Métricas para HPA | metrics-server v0.9.1 |
| Kafka | Strimzi 1.4.0 (Kafka 4.4.0) |
| Prometheus y Grafana | kube-prometheus-stack 96.2.2 |
| Helm | v4.3.3 |

## 1. Máquinas

Propuesta para la prueba gratuita de Google Cloud (tope de 8 vCPU a la vez). El presupuesto de capacidad está en [`docs/acuerdos-infra.md`](../../docs/acuerdos-infra.md) §1.1.

| Nodo | Tipo | Disco | Rol |
|---|---|---|---|
| `t23-control` | `e2-standard-4` (4 vCPU, 16 GB) | 50 GB | Plano de control, capa de datos (`ticketera.io/datos=si`), un broker, Prometheus |
| `t23-worker-1` | `e2-standard-2` (2 vCPU, 8 GB) | 50 GB | Aplicaciones, un broker |
| `t23-worker-2` | `e2-standard-2` (2 vCPU, 8 GB) | 50 GB | Aplicaciones, un broker |

Imagen Ubuntu 24.04 LTS, misma zona para los tres. Se crean desde la consola web o con `gcloud` a mano (referencia, ajustar zona y proyecto):

```bash
gcloud compute instances create t23-control --zone us-central1-a --machine-type e2-standard-4 \
  --image-family ubuntu-2404-lts-amd64 --image-project ubuntu-os-cloud --boot-disk-size 50GB --tags t23-k8s
gcloud compute instances create t23-worker-1 t23-worker-2 --zone us-central1-a --machine-type e2-standard-2 \
  --image-family ubuntu-2404-lts-amd64 --image-project ubuntu-os-cloud --boot-disk-size 50GB --tags t23-k8s
```

Reglas de firewall. Dentro de la VPC, la red `default` ya permite todo el tráfico interno (API 6443, kubelet 10250, VXLAN UDP 4789, NodePorts). Desde fuera, abrir **solo a las IP del equipo y del auxiliar**:

| Puerto | Para qué |
|---|---|
| TCP 22 | SSH |
| TCP 6443 | kubectl desde las máquinas del equipo |
| TCP 30090 | Fachada gRPC (k6, grpcurl) |
| TCP 30180 | Keycloak (pedir tokens) |

```bash
gcloud compute firewall-rules create t23-k8s-externo --network default --target-tags t23-k8s \
  --allow tcp:22,tcp:6443,tcp:30090,tcp:30180 --source-ranges <IP-1>/32,<IP-2>/32
```

Grafana y Prometheus no se exponen: se usan con `kubectl port-forward`. Apagar las VMs cuando no se usen; los volúmenes `local-path` viven en el disco de cada VM y sobreviven al apagado.

Con máquinas locales (VirtualBox, Proxmox, equipos físicos) los pasos son los mismos: tres máquinas Ubuntu 24.04 con IP fija en la misma red, 2 vCPU y 8 GB como mínimo cada una. Si la red local usa `10.32.0.0/16`, cambiar `POD_CIDR` en `versiones.env` antes de empezar.

## 2. Instalación

Copiar la carpeta `fase2/infra` a cada nodo (por ejemplo con `gcloud compute scp --recurse` o `git clone`).

```bash
# En los tres nodos
sudo infra/kubeadm/01-preparar-nodo.sh

# Solo en el nodo de control (IP_PUBLICA = IP externa de t23-control)
sudo IP_PUBLICA=<ip-externa> infra/kubeadm/02-iniciar-control.sh
# Imprime "kubeadm join ..." con su token: ejecutarlo como root en cada worker

# Desde el nodo de control o una máquina con ~/.kube/config de administrador y helm 4
URL_PUBLICA_KEYCLOAK=http://<ip-externa>:30180 infra/instalar.sh
infra/kubeadm/verificar-cluster.sh       # evidencia en docs/evidencias/plataforma/cluster-*.txt
infra/verificar-plataforma.sh            # evidencia en docs/evidencias/plataforma/plataforma-*.txt
```

Para usar kubectl desde otra máquina: copiar `/etc/kubernetes/admin.conf` del nodo de control y cambiar en él la IP privada por la externa (el certificado ya la incluye). Ese archivo es una credencial de administrador: no se sube al repositorio ni se comparte por chat.

## 3. Decisiones y límites

- **Un solo nodo de control.** Si cae, lo que ya corre sigue funcionando, pero no se programan pods nuevos ni responde `kubectl`. La alta disponibilidad del plano de control es un extra que no se implementa.
- **La capa de datos vive en el nodo de control** (PostgreSQL, Redis, Prometheus, operador Strimzi). Drenar cualquier worker no la toca. Si ese nodo se cae, la venta se detiene hasta que vuelva: sus volúmenes son locales. Detalle y alternativas en el [ADR-010](../../docs/adr/ADR-010-topologia-del-cluster-y-servicios-con-estado.md).
- **Calico en lugar de Flannel**, porque Flannel no aplica NetworkPolicy y el contrato de Pagos (D3) la necesita.
- **VXLAN en lugar de IP-in-IP**, porque GCP filtra el protocolo IP 4 entre VMs salvo con una regla específica; VXLAN va sobre UDP y ya está permitido dentro de la VPC.
- **metrics-server con `--kubelet-insecure-tls`.** kubeadm emite certificados autofirmados para el kubelet; la alternativa (`serverTLSBootstrap` y aprobar cada CSR) no aporta a esta fase. Solo afecta al canal metrics-server → kubelet dentro de la VPC.
- **kubelet reserva** 200m de CPU y 512 MiB por nodo para el sistema y desaloja pods con menos de 200 MiB libres, para que la venta flash no deje sin memoria a un nodo.
