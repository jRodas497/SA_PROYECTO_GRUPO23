# Ansible: instalación del clúster (T11)

Convierte los scripts de la Fase 2 ([`fase2/infra/kubeadm`](../../../fase2/infra/kubeadm)) en un playbook idempotente. Prepara los nodos (containerd, kubeadm, kubelet), inicia el control, instala Calico y une los workers, sin pasos manuales. Se puede ejecutar todas las veces que haga falta: lo que ya está hecho no se repite.

Las versiones son las de la Fase 2 ([`group_vars/all.yml`](group_vars/all.yml)): Kubernetes v1.36.8, Calico v3.33.1 con VXLAN y pods en `10.32.0.0/16`, y containerd de Ubuntu 24.04 con cgroup `systemd`.

| Play | Rol | Equivale a | Hosts |
|---|---|---|---|
| Preparar todos los nodos | [`nodo`](roles/nodo/tasks/main.yml) | `01-preparar-nodo.sh` | control y workers |
| Iniciar el plano de control y Calico | [`control`](roles/control/tasks/main.yml) | `02-iniciar-control.sh` | control |
| Unir los workers | [`worker`](roles/worker/tasks/main.yml) | `kubeadm join` a mano | workers |
| Verificar el clúster | (en [`sitio.yml`](sitio.yml)) | `verificar-cluster.sh` (parte) | control |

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

## Decisiones

- **Idempotencia.** `kubeadm init` y `kubeadm join` solo corren si el nodo no está inicializado: `creates` revisa `admin.conf` o `kubelet.conf`. Calico se aplica solo si su operador no existe. La configuración de containerd se genera una sola vez.
- **Token de unión de corta duración.** Cada worker que todavía no está unido pide al control un token de 30 minutos. Ese comando y el `join` llevan `no_log: true` para que el token no quede en la salida.
- **Versión congelada.** kubelet, kubeadm y kubectl quedan en `hold`: una actualización automática de Ubuntu no cambia el clúster.
- **Repositorio en formato deb822** con la llave descargada por Ansible. Por eso el nodo necesita `python3-debian`, que se instala con los paquetes base.

## Pruebas

```bash
infra/ansible/probar.sh   # sintaxis, inventario y ansible-lint (perfil production) si está instalado
```

**Ensayo local del rol `nodo` (20/12/2026).** Se corrió dos veces sobre un contenedor Ubuntu 24.04 con systemd (Podman sin privilegios), saltando las tareas del kernel (`--skip-tags nucleo`: swap, módulos y sysctl).

- Primera ejecución: `changed=10`, `failed=0`.
- Segunda ejecución: `changed=0`.
- Quedaron instalados kubeadm y kubelet v1.36.8 en `hold`, containerd 2.2.1 activo con `SystemdCgroup = true` y kubelet habilitado.
- El ensayo encontró que faltaba `python3-debian`, ya corregido.

No reemplaza la ejecución en las VMs de GCP: `kubeadm init`, Calico y el `join` solo se pueden probar ahí.
