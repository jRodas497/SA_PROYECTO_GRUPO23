# Ansible: instalación del clúster (T11)

Convierte los scripts de la Fase 2 ([`fase2/infra/kubeadm`](../../../fase2/infra/kubeadm)) en un playbook idempotente. Prepara los nodos (containerd, kubeadm, kubelet), inicia el control, instala Calico y une los workers, sin pasos manuales. Se puede ejecutar todas las veces que haga falta: lo que ya está hecho no se repite.

Las versiones son las de la Fase 2 ([`group_vars/all.yml`](group_vars/all.yml)): Kubernetes v1.36.8, Calico v3.33.1 con VXLAN y pods en `10.32.0.0/16`, y containerd de Ubuntu 24.04 con cgroup `systemd`.

| Play | Rol | Equivale a | Hosts |
|---|---|---|---|
| Preparar todos los nodos | [`nodo`](roles/nodo/tasks/main.yml) | `01-preparar-nodo.sh` | control y workers |
| Iniciar el plano de control y Calico | [`control`](roles/control/tasks/main.yml) | `02-iniciar-control.sh` | control |
| Unir los workers | [`worker`](roles/worker/tasks/main.yml) | `kubeadm join` a mano | workers |
| Verificar el clúster | (en [`sitio.yml`](sitio.yml)) | `verificar-cluster.sh` (parte) | control |

Después de `sitio.yml` se ejecutan otros cuatro playbooks, en este orden:

| Playbook | Rol | Para qué |
|---|---|---|
| [`registro.yml`](registro.yml) | [`registro`](roles/registro/tasks/main.yml) | Los nodos descargan imágenes de Artifact Registry sin llaves (T12, [registro-iam-y-costos.md](../../docs/registro-iam-y-costos.md)) |
| [`accesos.yml`](accesos.yml) | [`accesos`](roles/accesos/tasks/main.yml) | Kubeconfig propio y permisos para cada función del equipo |
| [`dependencias.yml`](dependencias.yml) | [`dependencias`](roles/dependencias/tasks/main.yml) | local-path, metrics-server, Kafka, PostgreSQL con réplica, Redis, Schema Registry, Keycloak y MLflow (T13, [dependencias](../dependencias/README.md)) |
| [`borde.yml`](borde.yml) | [`borde`](roles/borde/tasks/main.yml) | Traefik, cert-manager, certificado de Let's Encrypt, rutas públicas y cliente de Keycloak (T14, [borde](../borde/README.md)) |

`borde` y `dependencias` instalan Helm con el rol [`helm`](roles/helm/tasks/main.yml), que también instala o actualiza cada chart solo cuando cambian su versión o sus valores.

## Requisitos

- ansible-core 2.15 o más nuevo en la máquina que ejecuta (probado con 2.20.7). No usa colecciones externas.
- Las VMs creadas por Terraform (T10) y el inventario generado:
  ```bash
  terraform -chdir=../terraform/produccion output -raw inventario_ansible > inventario.ini
  ```
- La IP de quien ejecuta en `cidrs_administracion` de Terraform.
- Acceso por OS Login: su llave registrada (`gcloud compute os-login ssh-keys add --key-file ~/.ssh/id_ed25519.pub`) y su usuario de OS Login (`gcloud compute os-login describe-profile`, campo `username`).

## Uso

```bash
cd infra/ansible
export USUARIO_OS_LOGIN=<usuario de OS Login>
ansible-playbook sitio.yml          # primera vez: instala todo; luego: 0 cambios
ansible-playbook sitio.yml          # segunda ejecución: debe terminar con changed=0
```

Ansible entra al control por su IP pública (`ip_publica_control`) y a los workers por su IP interna, saltando por el control (`group_vars/workers.yml`). El kubeconfig de administrador queda solo en el control, en `/etc/kubernetes/admin.conf` y en `~/.kube/config` de quien ejecutó. No se copia a ninguna otra máquina ni se sube a Git.

## Accesos del equipo

```bash
ansible-playbook accesos.yml        # deja kubeconfig/<función>.yaml en esta carpeta (ignorada por Git)
```

Cada función recibe su propio kubeconfig, con un certificado que vence a los 14 días. El archivo solo dice quién es; lo que puede hacer está en el RBAC del clúster. Los nombres y alcances están en [`roles/accesos/defaults/main.yml`](roles/accesos/defaults/main.yml) y son una propuesta para H0:

| Función | Alcance | Qué puede hacer |
|---|---|---|
| `plataforma`, `operacion` | `administracion` | Todo. Operación lo necesita para instalar charts con CRD y ClusterRole (observabilidad, Jenkins) |
| `aplicacion` | `equipo` | Leer todo menos los Secrets, incluidos nodos, Kafka y certificados; editar en `aplicacion`; `port-forward` en `observabilidad` y `plataforma` |

- **Entregar:** cada archivo lleva una llave privada. Se manda a su dueño por un canal privado, nunca por Git ni por el grupo. Se usa con `export KUBECONFIG=<ruta>` desde una IP de `cidrs_administracion`.
- **Quitar o cambiar un acceso:** editar la lista y volver a ejecutar el playbook. Surte efecto con el archivo ya entregado. Un certificado de cliente no se puede revocar, así que sin su permiso queda inservible.
- **Renovar un archivo:** borrarlo de `kubeconfig/` y ejecutar de nuevo. Si el clúster se reinstala, cambia su autoridad certificadora y hay que borrar los tres.
- **`plataforma` queda en lectura para `equipo` a propósito.** Editar en un namespace incluye usar sus cuentas de servicio, y ahí están las de Jenkins y Strimzi, que alcanzan los Secrets de otros namespaces.
- **Jenkins no recibe kubeconfig.** Corre dentro del clúster con su cuenta de servicio y el RBAC de [`rbac-jenkins.yaml`](../../../fase2/infra/k8s/rbac-jenkins.yaml), con un token que Kubernetes renueva solo.

## Decisiones

- **Idempotencia.** `kubeadm init` y `kubeadm join` solo corren si el nodo no está inicializado: `creates` revisa `admin.conf` o `kubelet.conf`. Calico se aplica solo si su operador no existe. La configuración de containerd se genera una sola vez.
- **Token de unión de corta duración.** Cada worker que todavía no está unido pide al control un token de 30 minutos. Ese comando y el `join` llevan `no_log: true` para que el token no quede en la salida.
- **Versión congelada.** kubelet, kubeadm y kubectl quedan en `hold`: una actualización automática de Ubuntu no cambia el clúster.
- **Repositorio en formato deb822** con la llave descargada por Ansible. Por eso el nodo necesita `python3-debian`, que se instala con los paquetes base.

## Pruebas

```bash
infra/ansible/probar.sh   # sintaxis de los cuatro playbooks, inventario y ansible-lint (perfil production) si está instalado
```

**Ensayo local del rol `nodo` (20/12/2026).** Se corrió dos veces sobre un contenedor Ubuntu 24.04 con systemd (Podman sin privilegios), saltando las tareas del kernel (`--skip-tags nucleo`: swap, módulos y sysctl).

- Primera ejecución: `changed=10`, `failed=0`.
- Segunda ejecución: `changed=0`.
- Quedaron instalados kubeadm y kubelet v1.36.8 en `hold`, containerd 2.2.1 activo con `SystemdCgroup = true` y kubelet habilitado.
- El ensayo encontró que faltaba `python3-debian`, ya corregido.

**Ensayo local de `accesos` y `registro` (20/12/2026).** Se corrieron en un clúster temporal de kind, que usa kubeadm (Kubernetes v1.36.4).

- `accesos`: primera ejecución `changed=6`, segunda `changed=0`. Con los kubeconfig entregados se revisaron 26 permisos, permitidos y prohibidos, y todos dieron lo esperado. Quitar a alguien, cambiar su alcance y sacar un namespace surtieron efecto sin repartir archivos nuevos.
- `registro`: el kubelet ejecutó el plugin y un registro falso recibió el token del nodo. Antes del rol, la misma descarga llegaba sin credenciales.

Los ensayos no reemplazan la ejecución en las VMs de GCP: `kubeadm init` con estas IP, Calico y el `join` solo se pueden probar ahí.
