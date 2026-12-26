# Plataforma en Google Cloud (Fase 3)

**T09, propuesta de Plataforma para H0.** Lo marcado *por confirmar* se decide en H0 o con el tutor. El recorrido completo, de un proyecto vacío a la URL pública, está en [plataforma-iac.md](plataforma-iac.md) (T16). Terraform (T10) y Ansible (T11) leen estos valores como variables: cambiar una decisión no obliga a reescribir el código.

## Índice

1. [Punto de partida: Fase 2](#1-punto-de-partida-fase-2)
2. [Restricciones](#2-restricciones)
3. [Topología propuesta](#3-topología-propuesta)
4. [Red](#4-red)
5. [IP públicas, dominio y TLS](#5-ip-públicas-dominio-y-tls)
6. [Firewall](#6-firewall)
7. [Acceso e identidades](#7-acceso-e-identidades)
8. [Contrato de Terraform](#8-contrato-de-terraform)
9. [Costo aproximado](#9-costo-aproximado)
10. [Lo que Plataforma necesita en H0](#10-lo-que-plataforma-necesita-en-h0)

## 1. Punto de partida: Fase 2

- Tres VMs **creadas a mano** en `us-central1-a`: control `e2-standard-4` y dos workers `e2-standard-2`, Ubuntu 24.04, red `default` y la regla `t23-k8s-externo` (22, 6443, 30090 y 30180 abiertos a las IP del equipo). Kubernetes v1.36.8 con kubeadm, Calico v3.33.1 en VXLAN, `local-path` y metrics-server ([`fase2/infra/kubeadm/README.md`](../../fase2/infra/kubeadm/README.md)).
- Consumo medido sin carga el 18/12 ([evidencia](../../fase2/docs/evidencias/plataforma/cluster-20261218T022510Z.txt)): control 612m de CPU y 3.5 GiB; workers 204m con 3.2 GiB y 341m con 2.0 GiB.
- [ADR-010](../../fase2/docs/adr/ADR-010-topologia-del-cluster-y-servicios-con-estado.md): la capa de datos vive en el nodo de control. El drain de un worker sigue vendiendo, pero el worker que queda no tiene CPU para todas las réplicas. El mismo ADR dice que un tercer worker lo resuelve sin cambiar manifiestos.

La Fase 3 conserva las versiones de la Fase 2 (Kubernetes v1.36.8, Calico v3.33.1, containerd de Ubuntu con cgroup `systemd`). Lo nuevo es que las máquinas, la red y el firewall salen de Terraform y la instalación sale de Ansible.

## 2. Restricciones

| Tema | Restricción |
|---|---|
| Cuota | La prueba gratuita permite **8 vCPU encendidas a la vez** y no admite aumentos de cuota |
| Costo | Solo créditos de la prueba. Ningún recurso de pago sin aprobación del equipo. Las máquinas se apagan fuera de las sesiones |
| Exposición | Puertos mínimos. API de Kubernetes solo desde las IP del equipo. Bases, Kafka, MLflow, Grafana, Jaeger y Jenkins nunca públicos |
| Secretos | Ninguno en Git ni en el estado de Terraform |
| Fallas de la calificación | VM apagada, Secret del certificado borrado, redirect de Keycloak cambiado, latencia inyectada y firewall cambiado a mano (drift) |

## 3. Topología propuesta

| Nodo | Tipo | vCPU / RAM | Disco | Rol |
|---|---|---|---|---|
| `t23-cp` | `e2-standard-2` | 2 / 8 GB | 50 GB `pd-balanced` | Solo plano de control (con su *taint*), sin aplicaciones ni datos |
| `t23-w1`, `t23-w2`, `t23-w3` | `e2-highmem-2` | 2 / 16 GB cada uno | 50 GB `pd-balanced` | Aplicaciones, un broker de Kafka por nodo, datos, observabilidad, Jenkins y el borde (Traefik) |
| **Total** | | **8 / 56 GB** | 200 GB | |

Por qué:

1. **Cabe justo en las 8 vCPU.** En la Fase 3 escasea la memoria más que la CPU. Se suman Loki, Alloy, el Collector de OpenTelemetry, Jaeger, Alertmanager, MLflow, el detector, el cliente web, Traefik, cert-manager y los agentes de Jenkins. `e2-highmem-2` duplica la RAM por vCPU por cerca de un 35 % más por hora.
2. **Tres workers.** Es la solución que el propio ADR-010 deja escrita para el drain. Kafka mantiene un broker por nodo con replicación 3 y mínimo 2 sin poner un broker en el nodo de control.
3. **El control no lleva carga.** Apagar un worker no toca el API. Apagar el control detiene `kubectl` y la reprogramación de pods, pero lo que ya corre sigue atendiendo si los datos no estaban en ese nodo.

Datos (**T13**): PostgreSQL corre con CloudNativePG, con un primario y una réplica síncrona en workers distintos y failover automático. Redis y MLflow quedan sin réplica, en un worker: ninguno está en la ruta de compra. Se descartaron los discos de red de GCP que se vuelven a montar en otro nodo, por el driver, la cuenta de servicio y los minutos que tarda el disco en soltarse de la VM caída. Qué sobrevive a una VM apagada, componente por componente, está en [dependencias](../infra/dependencias/README.md#qué-pasa-si-se-apaga-una-vm). Hasta probarlo en GCP (T15) no se afirma alta disponibilidad de datos.

| | A. Igual que la Fase 2 | **B. Propuesta** | C. 1 + 3, todo `e2-standard-2` |
|---|---|---|---|
| Nodos | control `e2-standard-4` + 2 workers | control `e2-standard-2` + 3 workers `e2-highmem-2` | control + 3 workers `e2-standard-2` |
| RAM total | 32 GB | **56 GB** | 32 GB |
| Cómputo encendido (aprox.) | 0.27 USD/h | **0.34 USD/h** | 0.27 USD/h |
| Se apaga un worker | Queda uno, sin CPU para las réplicas desalojadas (ADR-010) | **Quedan dos** | Quedan dos |
| Se apaga el control | La venta se detiene: los datos están ahí | **Cae el API; la venta sigue** si los datos están en workers | Igual que B |
| Riesgo | Memoria corta para la Fase 3 | Costo algo mayor | Memoria justa |

En Terraform la topología es un mapa en `terraform.tfvars`. Una validación rechaza cualquier combinación que pase de 8 vCPU.

## 4. Red

| Recurso | Valor |
|---|---|
| VPC | `t23-red`, modo personalizado. No trae reglas por defecto: todo lo que entra está en la sección 6 |
| Subred | `t23-nodos`, `10.10.0.0/24` en `us-central1`, con Private Google Access (Artifact Registry y Cloud Storage sin pasar por internet) |
| IP internas fijas | `t23-cp` 10.10.0.10, workers 10.10.0.11 a 10.10.0.13. Así kubeadm y el inventario no cambian al apagar y encender |
| Pods y Services | `10.32.0.0/16` (Calico VXLAN) y `10.96.0.0/12`, igual que en la Fase 2 |
| Salida a internet | Cloud NAT para los workers, que no tienen IP pública. El control sale por su propia IP |
| Zona | `us-central1-a` para los cuatro nodos. El clúster no sobrevive a la caída de la zona entera (límite documentado) |

## 5. IP públicas, dominio y TLS

| Tema | Propuesta |
|---|---|
| `t23-ip-borde` | IP estática regional en un **balanceador de red de paso** con los tres workers y un health check. Traefik corre en cada worker y recibe el 80 y el 443 del nodo por `hostPort` ([borde, T14](../infra/borde/README.md)). Si se apaga un worker, el balanceador deja de enviarle tráfico tras unos segundos y el celular sigue comprando |
| `t23-ip-control` | IP estática solo para SSH y el API (6443), abiertos a las IP del equipo. El certificado del API la incluye, así que el kubeconfig sigue sirviendo después de apagar y encender |
| Dominio | sslip.io sobre la IP del borde: `ticketera.<ip-con-guiones>.sslip.io` para el cliente y Envoy, y `auth.<ip-con-guiones>.sslip.io` para Keycloak. Rutas y hosts exactos con Aplicación (T14 y T17), *por confirmar* |
| TLS | cert-manager con Let's Encrypt y reto HTTP-01 a través de Traefik. Let's Encrypt emite como máximo **5 certificados por semana para el mismo conjunto de nombres**, así que los ensayos van contra el emisor de *staging* y se guarda un respaldo del Secret (T14 y T15) |
| Controlador de Ingress | Traefik. Ingress NGINX de la comunidad se retiró en marzo de 2026 y ya no recibe parches de seguridad ([ADR-016](adr/ADR-016-borde-traefik-y-balanceador.md)) |

## 6. Firewall

Todas las reglas viven en Terraform; lo que no aparece aquí se niega. Un cambio a mano en estas reglas aparece como diferencia en `terraform plan` y se revierte con `terraform apply`. Una regla nueva creada a mano no está en el estado de Terraform y no aparece en el plan: se busca con `gcloud compute firewall-rules list`.

| Regla | Origen | Destino (etiqueta) | Puertos | Para qué |
|---|---|---|---|---|
| `t23-interno` | `10.10.0.0/24` y `10.32.0.0/16` | `t23-nodo` | TCP, UDP e ICMP | Tráfico del clúster: API, kubelet, VXLAN (UDP 4789) y NodePorts |
| `t23-admin` | IP del equipo y del auxiliar (`/32`) | `t23-control` | TCP 22 y 6443 | SSH y kubectl |
| `t23-web` | `0.0.0.0/0` | `t23-borde` | TCP 80 y 443 | Celular. HTTP queda abierto solo para el reto ACME y la redirección a HTTPS |
| `t23-salud` | Rangos de health check de Google (`35.191.0.0/16`, `209.85.152.0/22`, `209.85.204.0/22`) | `t23-borde` | TCP 8080 | Health check del balanceador (`/ping` de Traefik) |

Se cierran los NodePorts públicos de la Fase 2 (30090 y 30180): Envoy y Keycloak se publican por el Ingress con TLS. Grafana, Prometheus, Jaeger, MLflow y Jenkins se usan con `kubectl port-forward`. Los workers solo aceptan SSH desde la VPC, usando el control como salto (`ProxyJump`).

## 7. Acceso e identidades

| Quién | Cómo entra | Permisos |
|---|---|---|
| Plataforma, que ejecuta Terraform | Credenciales de su propia cuenta (`gcloud auth application-default login`) o Cloud Shell | Editor y administrador de IAM del proyecto, *por confirmar* con el dueño del proyecto |
| Resto del equipo | OS Login para SSH; kubeconfig propio por función, con vencimiento y entregado fuera de Git ([accesos del equipo](../infra/ansible/README.md#accesos-del-equipo)) | `roles/compute.osAdminLogin`, lector del proyecto y lector del bucket de estado (para `terraform plan`) |
| Auxiliar | Su IP en `t23-admin`; acceso a la consola si lo pide | *Por confirmar* |
| VMs | Cuenta de servicio `t23-nodos`: solo lectura del repositorio de imágenes (T12), sin roles en el proyecto | Nada de escritura. Cualquier pod puede pedir el token de la VM al servidor de metadatos |
| Jenkins | Cuenta de servicio `t23-jenkins` con escritura solo en el repositorio de imágenes, por tokens de 30 minutos sin llaves ([registro-iam-y-costos.md](registro-iam-y-costos.md)). En el clúster, su cuenta de servicio con RBAC restringido, sin kubeconfig | Nada en Git ni en el estado |

No se crean llaves de cuentas de servicio con Terraform: la llave privada quedaría guardada en el estado.

## 8. Contrato de Terraform

Estado remoto en un bucket de Cloud Storage con versionado y sin acceso público, creado por su propio Terraform ([`infra/terraform/estado`](../infra/terraform/estado)). Las salidas que consume el resto del equipo:

| Salida | Para qué | Quién la usa |
|---|---|---|
| `ip_borde` y `dominio` | URLs públicas, Ingress, redirect de Keycloak | Plataforma (T14), Aplicación (T18 y T19) |
| `ip_control` | kubeconfig y SSH | Todo el equipo |
| `nodos` | Nombre, IP interna y rol de cada nodo | Ansible (T11) |
| `inventario_ansible` | Inventario listo para T11 | Plataforma |
| `repositorio_imagenes` (T12) | `us-central1-docker.pkg.dev/<proyecto>/t23-imagenes` | Operación (T02) |
| `cuenta_jenkins` y `audiencia_jenkins` (T12) | Token corto de Jenkins para publicar imágenes | Operación (T02) |

Ninguna salida contiene secretos.

## 9. Costo aproximado

Precios de lista de `us-central1` en diciembre de 2026, redondeados. Confirmar en la consola antes del primer `apply`.

| Recurso | Encendido | Apagado |
|---|---|---|
| Cómputo (topología B) | 0.34 USD/h | 0 |
| 4 discos de 50 GB `pd-balanced` | 0.03 USD/h | 0.03 USD/h |
| 2 IP estáticas, regla de reenvío del balanceador y Cloud NAT | 0.04 USD/h | 0.04 USD/h |
| **Total aproximado** | **0.41 USD/h, unos 10 USD por día completo** | **0.07 USD/h, unos 1.7 USD por día** |

El bucket de estado cabe en la capa gratuita (5 GB en `us-central1`). Las VMs se apagan y encienden con `terraform apply -var encendido=false` o `-var encendido=true`, de modo que el estado no queda en *drift*.

## 10. Lo que Plataforma necesita en H0

1. Proyecto y cuenta: ¿se reutiliza el proyecto de la Fase 2? Quién es el custodio y cuántos créditos quedan.
2. Apagar y luego borrar las tres VMs de la Fase 2: ocupan las 8 vCPU y Terraform no puede crear las nuevas mientras estén encendidas.
3. IP públicas (`/32`) del equipo y del auxiliar para `t23-admin`.
4. Aprobación del costo (sección 9) y del presupuesto con alertas (T12).
5. Topología: B (propuesta), A o C.
6. Tutor: ¿qué alta disponibilidad espera?, ¿se debe sobrevivir al apagado del nodo de control?
7. Aplicación: hosts y rutas públicas, gRPC-Web o JSON, y redirect URIs del cliente.
8. Operación: memoria de Loki, Jaeger, Collector y Jenkins, para cerrar el dimensionamiento.
9. Numeración de ADR. La Fase 2 llegó a 014. Propuesta: 015–017 Plataforma (dominio y TLS, topología), 018–020 Operación (SLOs y alertas), 021–023 Aplicación (puente gRPC, umbral del detector). Plataforma escribió [ADR-015](adr/ADR-015-dominio-y-tls.md), [ADR-016](adr/ADR-016-borde-traefik-y-balanceador.md) y [ADR-017](adr/ADR-017-topologia-y-alta-disponibilidad.md); Aplicación, ADR-021 y ADR-022.
