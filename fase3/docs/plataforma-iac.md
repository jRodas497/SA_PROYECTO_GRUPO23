# Infraestructura como código de la Fase 3 (T16)

**Borrador de Plataforma.** Recorre la plataforma de punta a punta: de un proyecto vacío de GCP a la URL pública, y de ahí al apagado y a la destrucción. Lo que todavía no se corrió en GCP está marcado *pendiente (T15)*. Los valores reales se completan después del primer `apply`.

## Índice

1. [Introducción](#1-introducción)
2. [Topología](#2-topología)
3. [Puertos](#3-puertos)
4. [Límites de la alta disponibilidad](#4-límites-de-la-alta-disponibilidad)
5. [De cero a la URL pública](#5-de-cero-a-la-url-pública)
6. [Archivos locales y secretos](#6-archivos-locales-y-secretos)
7. [Cambios y rollback](#7-cambios-y-rollback)
8. [Apagar y reencender](#8-apagar-y-reencender)
9. [Destruir después de la calificación](#9-destruir-después-de-la-calificación)
10. [Captura de créditos](#10-captura-de-créditos)
11. [Pendientes](#11-pendientes)

## 1. Introducción

En la Fase 2 el clúster se armó a mano: las VMs y el firewall desde la consola, y kubeadm con scripts. En la Fase 3, todo lo de Plataforma sale del repositorio. Nada se crea en la consola. Un cambio hecho a mano en un recurso de Terraform aparece en `terraform plan` y se revierte con `terraform apply`. Lo que se crea a mano no está en el estado y no aparece en el plan.

| Capa | Herramienta | Código | Detalle |
|---|---|---|---|
| APIs del proyecto, bucket del estado y presupuesto | Terraform, con estado local | [`infra/terraform/estado`](../infra/terraform/estado) | [Terraform](../infra/terraform/README.md), [registro y costos](registro-iam-y-costos.md) §5 |
| Red, firewall, IP, balanceador, VMs, repositorio de imágenes e identidades | Terraform, con estado en el bucket | [`infra/terraform/produccion`](../infra/terraform/produccion) | [plataforma-gcp.md](plataforma-gcp.md), [registro y costos](registro-iam-y-costos.md) |
| containerd, kubeadm, kubelet y Calico | Ansible: `sitio.yml` | [`infra/ansible`](../infra/ansible) | [Ansible](../infra/ansible/README.md) |
| Descarga de imágenes en los nodos | Ansible: `registro.yml` | [`infra/registro`](../infra/registro) | [registro y costos](registro-iam-y-costos.md) §4 |
| Kubeconfig y permisos de cada función | Ansible: `accesos.yml` | [`roles/accesos`](../infra/ansible/roles/accesos) | [Ansible](../infra/ansible/README.md#accesos-del-equipo) |
| PostgreSQL, Redis, Kafka, Schema Registry, Keycloak y MLflow | Ansible con Helm y kustomize: `dependencias.yml` | [`infra/dependencias`](../infra/dependencias) | [dependencias](../infra/dependencias/README.md) |
| Traefik, cert-manager, certificado y rutas | Ansible con Helm: `borde.yml` | [`infra/borde`](../infra/borde) | [borde](../infra/borde/README.md) |
| Servicios, cliente web y detector | Jenkins, a cargo de Operación | Charts de cada servicio | [ADR-013](../../fase2/docs/adr/ADR-013-pipeline-de-entrega.md) |

Decisiones: [ADR-015](adr/ADR-015-dominio-y-tls.md) (dominio y TLS), [ADR-016](adr/ADR-016-borde-traefik-y-balanceador.md) (entrada pública) y [ADR-017](adr/ADR-017-topologia-y-alta-disponibilidad.md) (topología y alta disponibilidad).

## 2. Topología

![Red, firewall, VMs y nodos en GCP](diagramas/plataforma-gcp.png)

Fuente editable: [`diagramas/plataforma-gcp.drawio`](diagramas/plataforma-gcp.drawio) (diagrams.net). También en [SVG](diagramas/plataforma-gcp.svg).

| Nodo | Tipo | IP interna | IP pública | Etiquetas de red | Lleva |
|---|---|---|---|---|---|
| `t23-cp` | `e2-standard-2` (2 vCPU, 8 GB), 50 GB `pd-balanced` | 10.10.0.10 | `t23-ip-control` | `t23-nodo`, `t23-control` | Solo el plano de control, con su *taint* |
| `t23-w1`, `t23-w2`, `t23-w3` | `e2-highmem-2` (2 vCPU, 16 GB), 50 GB `pd-balanced` | 10.10.0.11 a 10.10.0.13 | Ninguna: salen por Cloud NAT | `t23-nodo`, `t23-borde` | Traefik, un broker de Kafka cada uno, datos, aplicaciones, observabilidad y Jenkins |

Todo en `us-central1-a`, en la VPC `t23-red`, subred `t23-nodos` (10.10.0.0/24). Pods en 10.32.0.0/16 (Calico con VXLAN) y Services en 10.96.0.0/12. Kubernetes v1.36.8 y Calico v3.33.1, las mismas versiones de la Fase 2.

**Valores reales** (se completan después del `apply` y de `sitio.yml`):

| Dato | Cómo se obtiene | Valor |
|---|---|---|
| Dominio | `terraform -chdir=infra/terraform/produccion output -raw dominio` | *pendiente* |
| URL pública | `https://ticketera.<dominio>` | *pendiente* |
| Emisor de los tokens | `https://auth.<dominio>/realms/ticketera` | *pendiente* |
| Nodos y versión | `kubectl get nodes -o wide`: 4 `Ready`, v1.36.8 | *pendiente* |
| IP del control | — | No se publica: está en los kubeconfig del equipo |

## 3. Puertos

### Desde fuera de la VPC

Lo que no está en esta tabla se niega. Las reglas están en [`firewall.tf`](../infra/terraform/produccion/firewall.tf).

| Puerto | Origen | Llega a | Regla | Para qué |
|---|---|---|---|---|
| TCP 443 | Internet | IP del borde → Traefik en los workers | `t23-web` | Sitio, fachada (gRPC-Web) y Keycloak, con TLS |
| TCP 80 | Internet | IP del borde → Traefik en los workers | `t23-web` | Reto ACME de Let's Encrypt y redirección a HTTPS |
| TCP 8080 | Rangos de health check de Google | Traefik en los workers (`/ping`) | `t23-salud` | Health check del balanceador |
| TCP 22 | IP `/32` del equipo y del auxiliar | Control | `t23-admin` | SSH (los workers, saltando por el control) |
| TCP 6443 | IP `/32` del equipo y del auxiliar | Control | `t23-admin` | API de Kubernetes (`kubectl`, Ansible) |

Los NodePorts de la Fase 2 (30090 de la fachada y 30180 de Keycloak) ya no se alcanzan desde internet. El de Keycloak ya no existe, y si el chart de la fachada todavía crea el suyo, solo responde dentro de la VPC.

### Entre nodos

La regla `t23-interno` permite todo entre los nodos (10.10.0.0/24) y los pods (10.32.0.0/16). Lo que usa el clúster:

| Puerto | Dónde escucha | Para qué |
|---|---|---|
| TCP 6443 | Control | API de Kubernetes |
| TCP 2379 y 2380 | Control | etcd; solo lo usa el API |
| TCP 10250 | Todos los nodos | kubelet: logs, `exec` y métricas |
| UDP 4789 | Todos los nodos | VXLAN de Calico: el tráfico entre pods de nodos distintos |
| TCP 80, 443 y 8080 | Workers | hostPort de Traefik (80→8000, 443→8443) y `/ping` |

### Dentro del clúster

Solo por Services. Ninguno sale de la VPC; las NetworkPolicy de cada capa limitan quién llega.

| Service | Namespace | Puerto | Quién llega |
|---|---|---|---|
| `fachada` (Envoy) | `plataforma` | 8080 (gRPC y gRPC-Web); 9902 (sondas y métricas) | Traefik, servicios |
| `keycloak` | `plataforma` | 8080; 9000 (salud y métricas) | Traefik (`/realms`, `/resources`), servicios |
| Kafka (Strimzi) | `plataforma` | 9092, sin TLS | Solo `aplicacion` y `plataforma` |
| `schema-registry` | `plataforma` | 8081 | Servicios |
| `mlflow` | `plataforma` | 5000 | Solo `aplicacion` y `plataforma` |
| `postgres-rw`, `postgres-ro`, `postgres` | `datos` | 5432; 9187 (métricas) | Servicios; métricas desde `observabilidad` |
| `redis` | `datos` | 6379 | Servicios |
| `cliente-web` | `aplicacion` | 8080 | Traefik |

**Desde fuera, a la fachada solo llega gRPC-Web** ([ADR-021](adr/ADR-021-puente-grpc-web.md)). Traefik le habla por HTTP/1.1, porque su proveedor de Ingress no lee el `appProtocol: kubernetes.io/h2c` del Service; solo el de Gateway API lo hace. Al navegador no le afecta: gRPC-Web manda el resultado de cada llamada en el cuerpo. Un cliente gRPC nativo (grpcurl, k6) se quedaría sin `grpc-status`, que viaja en los trailers, y Envoy descarta los trailers en HTTP/1.1. Esto último no se probó. Por eso las pruebas con gRPC nativo corren dentro del clúster. Si hiciera falta desde fuera, se agrega al Service `fachada` la anotación `traefik.ingress.kubernetes.io/service.serversscheme: h2c`.

Grafana, Prometheus, Jaeger, MLflow, Jenkins y la consola de Keycloak se usan con `kubectl port-forward`.

## 4. Límites de la alta disponibilidad

El detalle, componente por componente, está en [dependencias](../infra/dependencias/README.md#qué-pasa-si-se-apaga-una-vm) y en [ADR-017](adr/ADR-017-topologia-y-alta-disponibilidad.md). Ninguna fila está probada en GCP todavía. El guion del ensayo que las prueba (T15) está en [plataforma-ensayo.md](plataforma-ensayo.md).

| Falla | Qué se espera | Probado |
|---|---|---|
| Se apaga un worker | La venta sigue. El balanceador deja de mandarle tráfico en unos 10 s. Si ahí estaba el primario de PostgreSQL, alrededor de un minuto sin escrituras (estimado) | *Pendiente (T15)* |
| Se borra un pod con volumen (PostgreSQL, Redis, MLflow) | Vuelve en el mismo nodo con sus datos. Si era el primario de PostgreSQL, el operador promueve la réplica | *Pendiente (T15)* |
| Se apaga el control | Lo que corre sigue atendiendo. Sin `kubectl`, sin reprogramar pods y sin failover de PostgreSQL hasta que vuelve | *Pendiente (T15)* |
| Se borra el Secret del certificado | Traefik sirve su certificado por defecto unos segundos y cert-manager pide otro. Plan B: el respaldo | En el ensayo local; GCP *pendiente (T15)* |
| Se cambia el firewall en la consola | Si cambió una regla `t23-*`, `terraform plan` muestra la diferencia y `terraform apply` la revierte. Una regla nueva creada a mano no aparece en el plan: se busca con `gcloud compute firewall-rules list` y se borra | *Pendiente (T15)* |

Lo que **no** sobrevive: dos VMs con PostgreSQL perdidas a la vez (no hay respaldo fuera del clúster), la caída de la zona `us-central1-a`, y los tres workers apagados. La alta disponibilidad del plano de control es un extra del enunciado y no cabe en 8 vCPU.

## 5. De cero a la URL pública

Todo se hace desde la máquina de quien administra (o Cloud Shell), por las APIs de Google y por SSH: no hay pasos en la consola. Los únicos pasos manuales están escritos aquí: las credenciales, la llave de OS Login y copiar las claves públicas del clúster a `terraform.tfvars`. Los tiempos de cada paso se registran en el ensayo de GCP (T15).

**0. Antes de empezar (H0).** Proyecto y custodio, créditos, las VMs de la Fase 2 borradas (ocupan las 8 vCPU), las IP `/32` del equipo y la aprobación del costo ([plataforma-gcp.md](plataforma-gcp.md) §10).

**1. Herramientas y credenciales**, con la cuenta propia de quien aplica. No se usan llaves de cuentas de servicio.

```bash
gcloud auth login
gcloud auth application-default login        # credenciales de Terraform
gcloud config set project <id-del-proyecto>
terraform version                            # 1.9 o más nuevo (probado con 1.17.3)
ansible --version                            # ansible-core 2.15 o más nuevo (probado con 2.20.7)
gcloud compute os-login ssh-keys add --key-file ~/.ssh/id_ed25519.pub
export USUARIO_OS_LOGIN=$(gcloud compute os-login describe-profile --format='value(posixAccounts[0].username)')
```

**2. Estado remoto y APIs.** `infra/terraform/estado` crea el bucket del estado, habilita las APIs y crea el presupuesto. Su propio estado queda local, porque el bucket todavía no existe. Comandos en [Terraform, "Primera vez"](../infra/terraform/README.md#primera-vez), paso 1.

**3. Producción.** `terraform plan -out`, revisar (4 VMs, 4 reglas, 2 IP, balanceador, NAT, repositorio e identidades) y `terraform apply` del plan. Después, `terraform output -raw inventario_ansible > ../../ansible/inventario.ini`. Comandos en [Terraform, "Primera vez"](../infra/terraform/README.md#primera-vez), paso 2.

**4. Kubernetes.**

```bash
cd infra/ansible
ansible-playbook sitio.yml      # prepara los nodos, kubeadm init, Calico y los workers
ansible-playbook sitio.yml      # la segunda debe terminar con changed=0
```

**5. Segundo `apply`: identidad de Jenkins.** Con el clúster arriba, se leen sus claves públicas (`kubectl get --raw /openid/v1/jwks`), se copian a `jwks_cluster` en `terraform.tfvars` y se aplica de nuevo. El plan no debe destruir nada ([registro y costos](registro-iam-y-costos.md) §3).

**6. Resto de la plataforma**, en este orden:

```bash
ansible-playbook registro.yml        # los nodos descargan de Artifact Registry con su cuenta
ansible-playbook accesos.yml         # kubeconfig/<función>.yaml: se entregan por un canal privado
ansible-playbook dependencias.yml    # datos, Kafka, Schema Registry, Keycloak y MLflow
ansible-playbook borde.yml                                         # certificado de staging
ansible-playbook borde.yml -e borde_emisor=letsencrypt-produccion  # cuando staging funciona
KUBECONFIG=kubeconfig/plataforma.yaml ../borde/respaldo-tls.sh guardar
```

**7. Entregar a los demás.**

| Qué | Para quién | De dónde sale |
|---|---|---|
| URL pública, emisor de Keycloak y rutas | Aplicación | Salida `dominio`; [borde](../infra/borde/README.md) |
| `MLFLOW_TRACKING_URI` y `POSTGRES_HOST` | Aplicación, Operación | ConfigMap `plataforma-direcciones` en `aplicacion` |
| Repositorio de imágenes, cuenta y audiencia de Jenkins | Operación | Salidas `repositorio_imagenes`, `cuenta_jenkins`, `audiencia_jenkins` |
| Kubeconfig de cada función | Cada función | `accesos.yml`, por un canal privado |

**8. Verificación.**

```bash
kubectl get nodes -o wide                       # 4 Ready; el control con su taint
kubectl -n datos get cluster postgres           # 2/2 instancias, "Cluster in healthy state"
kubectl -n plataforma get kafka,deploy          # Kafka Ready; Schema Registry, Keycloak y MLflow disponibles
kubectl -n borde get certificate                # ticketera-tls READY True
curl -sI https://ticketera.<dominio>/ | head -1 # responde por HTTPS con el certificado de Let's Encrypt
```

Las verificaciones completas de cada parte están en [dependencias](../infra/dependencias/README.md#verificación) y en [borde](../infra/borde/README.md#verificación).

## 6. Archivos locales y secretos

Ningún secreto va a Git ni al estado de Terraform. Estos archivos se generan en la máquina de quien administra y los `.gitignore` de cada carpeta los excluyen:

| Archivo | Contiene | Lo genera |
|---|---|---|
| `infra/terraform/produccion/terraform.tfvars` | Id del proyecto, IP del equipo, claves públicas del clúster | A mano, desde `terraform.tfvars.ejemplo` |
| `infra/terraform/produccion/estado.gcs.tfbackend` | Nombre del bucket | Salida de `estado` |
| `infra/terraform/estado/terraform.tfstate` | Estado del bucket y del presupuesto | `terraform apply` en `estado` |
| `infra/ansible/inventario.ini` | IP de los nodos | Salida `inventario_ansible` |
| `infra/ansible/kubeconfig/*.yaml` | Llave privada de cada función | `accesos.yml` |
| `infra/borde/respaldo/ticketera-tls.json` | Llave privada del certificado | `respaldo-tls.sh guardar` |

Las contraseñas de las bases y de Keycloak viven solo como Secrets dentro del clúster. `dependencias.yml` las crea si faltan y nunca las muestra.

## 7. Cambios y rollback

Todo cambio entra por un PR y se aplica desde el repositorio. Volver atrás es revertir el commit y aplicar de nuevo. El "rápido" de cada fila es para una urgencia, y después se corrige en Git: si no, la siguiente corrida vuelve a aplicar lo del repositorio.

| Qué cambia | Cómo se despliega | Rollback | Cuidado |
|---|---|---|---|
| Red, firewall, IP, VMs (Terraform) | `terraform plan -out`, revisar, `terraform apply` del plan | Revertir y aplicar. Si el estado se daña, el bucket guarda las versiones anteriores del objeto | Recrear una VM borra su disco y los datos de `local-path` que tenga: una a la vez y con las copias de los datos sanas |
| Nodos y Kubernetes (Ansible) | Editar `group_vars` o el rol y correr `sitio.yml` | Revertir y correr de nuevo | Las versiones de kubeadm, kubelet y kubectl quedan retenidas (`hold`). Cambiar la versión de un clúster en marcha es `kubeadm upgrade`, que los roles no hacen |
| Charts del borde y de los operadores | Cambiar versión o valores y correr el playbook: el rol `helm` instala solo si cambiaron | Revertir y correr. Rápido: `helm -n <ns> rollback <release>` | Los CRD no siempre vuelven atrás con el chart: revisar las notas de la versión antes |
| Manifiestos de dependencias (kustomize) | `ansible-playbook dependencias.yml --tags <parte>` | Revertir y correr la misma etiqueta | Los datos no vuelven atrás con el manifiesto. Un cambio de versión mayor de PostgreSQL no se revierte |
| Certificado | cert-manager lo renueva solo | `respaldo-tls.sh restaurar` | El respaldo lleva la llave privada |
| Servicios, cliente web y detector | Pipeline de Jenkins con Helm, a cargo de Operación ([ADR-013](../../fase2/docs/adr/ADR-013-pipeline-de-entrega.md)) | El pipeline vuelve atrás si falla el despliegue o la prueba de humo; por método, en la fachada ([ADR-011](../../fase2/docs/adr/ADR-011-fachada-envoy-por-metodo.md)) | El rollback no revierte la base: una migración debe servirle también a la versión anterior |

## 8. Apagar y reencender

Siempre con Terraform, nunca desde la consola: así el estado no queda en *drift* ([registro y costos](registro-iam-y-costos.md) §7).

**Apagar**, al terminar cada sesión:

```bash
terraform -chdir=infra/terraform/produccion apply -var encendido=false
```

Se apagan las cuatro VMs. Se conservan los discos, las dos IP estáticas, las reglas y el balanceador: unos 0.07 USD/h, contra 0.41 USD/h encendido.

**Encender:**

```bash
terraform -chdir=infra/terraform/produccion apply -var encendido=true
```

Las IP no cambian, así que el dominio, el certificado y los kubeconfig siguen sirviendo. Después de encender:

| Revisar | Comando | Qué se espera |
|---|---|---|
| Nodos | `kubectl get nodes` | 4 `Ready` |
| PostgreSQL | `kubectl -n datos get cluster postgres` | `Cluster in healthy state`. El primario puede haber cambiado de worker |
| Kafka | `kubectl -n plataforma get kafka` | `Ready` |
| Pods con fallas | `kubectl get pods -A \| grep -v -E 'Running\|Completed'` | Ninguno después de unos minutos. Los servicios que arrancan antes que sus dependencias se reinician solos hasta encontrarlas |
| Borde | `kubectl -n borde get certificate` y `curl -sI https://ticketera.<dominio>/` | `READY True` y respuesta por HTTPS |

El tiempo hasta que la URL responde se mide en el ensayo (*pendiente, T15*).

**Día de la calificación (31/12).** Encender temprano, revisar el saldo de créditos y correr la tabla anterior. Todo queda encendido durante la calificación.

## 9. Destruir después de la calificación

Solo después del 31/12 y con la evidencia ya en el repositorio:

1. **Antes:** la evidencia y el tag `v3.0.0` en el repositorio (sin mover tags anteriores) y la captura final de créditos (sección 10).
2. **Destruir** producción, vaciar el bucket y destruir el estado, y **buscar residuos**: comandos en [registro y costos](registro-iam-y-costos.md) §8. Cada lista debe salir vacía.
3. **Limpiar las máquinas del equipo:** borrar `kubeconfig/` y `respaldo/` (llevan llaves privadas), `terraform.tfvars` e `inventario.ini`, y quitar la llave de OS Login (`gcloud compute os-login ssh-keys remove --key-file ~/.ssh/id_ed25519.pub`).

## 10. Captura de créditos

El enunciado pide una captura del consumo al momento de la entrega, sin datos sensibles.

1. **Cuándo:** el 29/12, antes de la entrega, y otra después de la calificación, antes de destruir.
2. **Dónde:** en la consola, *Facturación → Créditos* (saldo restante) y *Facturación → Informes*, filtrado por el proyecto (gasto por servicio).
3. **Qué tapar antes de guardar:** el id de la cuenta de facturación, el id del proyecto, correos y nombres.
4. **Dónde guardarla:** `fase3/docs/evidencias/plataforma/creditos-AAAAMMDD.png`, y anotar los valores aquí:

| Fecha | Créditos restantes | Gasto del proyecto en la Fase 3 | Captura |
|---|---|---|---|
| 29/12/2026 | *pendiente* | *pendiente* | *pendiente* |
| Después del 31/12 | *pendiente* | *pendiente* | *pendiente* |

## 11. Pendientes

- **H0:** proyecto y créditos (E1, E10), VMs de la Fase 2 (E2), IP del equipo (E3), costo (E4), topología (E5), numeración de los ADR (E9) y alcance de los accesos (E12).
- **Tutor (E6):** qué alta disponibilidad espera.
- **GCP:** los valores reales de la sección 2, los tiempos de las secciones 5 y 8, y las pruebas de la sección 4 (T15, con el guion de [plataforma-ensayo.md](plataforma-ensayo.md)).
- **Captura de créditos** (sección 10).
- **Revisión del equipo** de ADR-015, ADR-016 y ADR-017.
