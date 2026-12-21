# Registro de imágenes, identidades y costos (T12)

Cómo llegan las imágenes al clúster sin llaves de cuentas de servicio, qué puede hacer cada identidad, cómo se vigila el gasto y cómo se apaga y se destruye todo al final. Complementa [plataforma-gcp.md](plataforma-gcp.md).

| Pieza | Dónde está |
|---|---|
| Repositorio y permisos | [`infra/terraform/produccion/registro.tf`](../infra/terraform/produccion/registro.tf) |
| Identidad de Jenkins | [`infra/terraform/produccion/jenkins.tf`](../infra/terraform/produccion/jenkins.tf) y [`infra/registro/token-registro.sh`](../infra/registro/token-registro.sh) |
| Descarga desde los nodos | [`infra/registro/credenciales-gcp`](../infra/registro/credenciales-gcp) y el rol [`registro`](../infra/ansible/roles/registro) de Ansible |
| Presupuesto y avisos | [`infra/terraform/estado/presupuesto.tf`](../infra/terraform/estado/presupuesto.tf) |

## 1. Repositorio de imágenes

- **Repositorio:** `t23-imagenes`, de tipo Docker, en `us-central1`, la misma región que el clúster.
- **Nombres:** cada imagen queda como `us-central1-docker.pkg.dev/<proyecto>/t23-imagenes/<servicio>:<commit>`. El prefijo es la salida `repositorio_imagenes` de Terraform.
- **Etiquetas inmutables:** una etiqueta de commit no puede apuntar después a otra imagen, así que lo que se despliega es lo que se probó. Publicar otra imagen con una etiqueta que ya existe falla.
- **Limpieza automática** (corre más o menos una vez al día):
  - siempre conserva las 10 versiones más recientes de cada imagen, que es el margen para volver atrás;
  - borra las versiones sin etiqueta después de un día;
  - borra las de más de 7 días que no estén entre esas 10.
- **Escaneo de vulnerabilidades:** apagado, porque se cobra por cada imagen publicada. Si se quiere, lo hace el pipeline.
- **Costo:** los primeros 0.5 GB al mes no se cobran; desde ahí son 0.10 USD por GB al mes. Las descargas de los nodos no salen de la región.

## 2. Identidades y permisos

| Identidad | Qué puede hacer | Cómo obtiene credenciales |
|---|---|---|
| `t23-nodos` (cuenta de las VMs) | Leer el repositorio, nada más. No tiene roles en el proyecto | Token del servidor de metadatos de la VM, que dura una hora y se renueva solo |
| `t23-jenkins` | Publicar imágenes en el repositorio (`artifactregistry.writer` sobre el repositorio). No puede borrar imágenes, cambiar permisos ni tocar otros recursos | Token de 30 minutos por Workload Identity Federation, solo desde el pod agente de Jenkins (`ci/agente`) |
| Quien ejecuta Terraform | Crear y cambiar la infraestructura y los permisos (`Owner`, por confirmar en H0) | Su propia cuenta: `gcloud auth application-default login` |
| Resto del equipo | SSH con OS Login y `kubectl` | `roles/compute.osAdminLogin` y lector del proyecto |

Los permisos se dan sobre el repositorio y no sobre el proyecto. No hay llaves de cuentas de servicio en Git, en el estado de Terraform ni en Secrets de Kubernetes.

Cualquier pod puede pedir el token de la VM al servidor de metadatos. Por eso `t23-nodos` solo lee. Un refuerzo opcional, que se puede decidir en H0, es una `GlobalNetworkPolicy` de Calico que niegue a los pods la salida a `169.254.169.254`. No afectaría al plugin del kubelet, que corre en la red del nodo y no en la de los pods.

## 3. Jenkins publica con un token corto

```text
pod agente (ci/agente)
  │ 1. token de Kubernetes con audiencia del proveedor (volumen proyectado, dura 1 h)
  ▼
STS (sts.googleapis.com) ── valida la firma con las claves públicas del clúster subidas al proveedor
  │ 2. token federado, solo si el sujeto es system:serviceaccount:ci:agente
  ▼
IAM Credentials ── el sujeto tiene roles/iam.workloadIdentityUser sobre t23-jenkins
  │ 3. token de t23-jenkins, dura 30 min
  ▼
docker login us-central1-docker.pkg.dev -u oauth2accesstoken
```

El API del clúster no es público, así que Google no puede leer sus claves por internet. Por eso las claves públicas se suben al proveedor, y eso pide dos `apply`:

1. **Primer `apply`** (T10 y T12): crea el pool `t23-cluster`, la cuenta `t23-jenkins`, el repositorio y los permisos.
2. **Después de `kubeadm init` (T11):** leer el emisor y las claves del clúster.
   ```bash
   kubectl get --raw /.well-known/openid-configuration   # "issuer": debe ser https://kubernetes.default.svc.cluster.local
   kubectl get --raw /openid/v1/jwks                     # claves públicas: no son secretas
   ```
3. **Guardar las claves en `terraform.tfvars`** (fuera de Git, como el resto de variables) y aplicar de nuevo:
   ```hcl
   jwks_cluster = <<-EOT
   {"keys":[{"use":"sig","kty":"RSA","kid":"...","alg":"RS256","n":"...","e":"AQAB"}]}
   EOT
   ```
   Si un `apply` posterior se hace sin `jwks_cluster`, el plan propone destruir el proveedor: en ese caso no se aplica. Si el clúster se reinstala, cambian las claves y hay que repetir el paso 3.
4. **Salidas para Operación:** `terraform output audiencia_jenkins` y `terraform output cuenta_jenkins`.

**Lo que cambia en el pod agente** (Operación, T02). El agente de la Fase 2 ya usa `serviceAccountName: agente` en `ci` y `automountServiceAccountToken: false`. Se agrega un token proyectado que solo sirve para el intercambio, porque su audiencia no es la del API de Kubernetes:

```yaml
spec:
  serviceAccountName: agente
  automountServiceAccountToken: false
  volumes:
    - name: token-gcp
      projected:
        sources:
          - serviceAccountToken:
              path: token
              audience: <salida audiencia_jenkins>
              expirationSeconds: 3600
  containers:
    - name: go            # cualquier contenedor con sh y curl
      volumeMounts:
        - { name: token-gcp, mountPath: /var/run/secrets/gcp, readOnly: true }
```

Al publicar, el script de imágenes de la Fase 2 sirve tal cual:
- `REGISTRO=<repositorio_imagenes>`;
- `REGISTRO_USUARIO=oauth2accesstoken`;
- `REGISTRO_TOKEN`, que es la salida de `AUDIENCIA=... CUENTA_SERVICIO=... fase3/infra/registro/token-registro.sh`.

El token llega a `docker login` por la entrada estándar y nunca aparece en el log del build.

## 4. Los nodos descargan con su propia cuenta

El kubelet tiene un mecanismo estándar para pedir credenciales de registro a un programa externo (*image credential provider*, estable desde Kubernetes 1.26). El rol `registro` de Ansible hace tres cosas en cada nodo:

1. Instala [`credenciales-gcp`](../infra/registro/credenciales-gcp), unas 60 líneas de Python 3 sin dependencias, en `/usr/local/lib/kubelet/credenciales`.
2. Escribe `/etc/kubernetes/credenciales-registro.yaml`, que asocia `us-central1-docker.pkg.dev` con ese plugin.
3. Agrega los flags `--image-credential-provider-config` y `--image-credential-provider-bin-dir` en `/etc/default/kubelet` y reinicia el kubelet. Reiniciar el kubelet no reinicia los pods.

Antes de descargar una imagen del repositorio, el kubelet ejecuta el plugin. El plugin pide el token de `t23-nodos` al servidor de metadatos y lo devuelve con el usuario `oauth2accesstoken`. El kubelet lo guarda hasta 5 minutos antes de que venza.

No hace falta `imagePullSecrets` en ningún namespace.

```bash
cd fase3/infra/ansible && USUARIO_OS_LOGIN=<usuario> ansible-playbook registro.yml   # después de sitio.yml
kubectl run prueba-registro --image=<repositorio_imagenes>/<servicio>:<commit> --restart=Never   # debe quedar Running
```

El playbook termina ejecutando el plugin en cada nodo, igual que lo haría el kubelet, y falla con un mensaje claro si no obtiene credenciales. El token nunca aparece en la salida.

## 5. Presupuesto y avisos de facturación

El presupuesto vive en el módulo `estado`, que se aplica una vez al principio. Así existe antes del primer gasto y no se pierde si se destruye y se recrea `produccion`.

| Decisión | Por qué |
|---|---|
| Gasto sin descontar créditos (`EXCLUDE_ALL_CREDITS`) | Con la prueba gratuita, los créditos dejan el gasto neto en cero y con el valor por defecto nunca llegaría un aviso. Lo que importa es cuánto saldo de créditos se consume |
| Periodo desde H0 (22/12), sin fecha de fin | El gasto de la Fase 2 no cuenta y el periodo no se reinicia el 1 de enero |
| Monto: el saldo de créditos que quede en H0 (150 por defecto) | Al 100 % se acabó el margen y hay que apagar |
| Avisos al 25, 50, 75, 90 y 100 % del gasto, y al 100 % del pronóstico | El pronóstico avisa antes de llegar |
| Destinatarios | Administradores de la cuenta de facturación siempre. Con `correos_avisos`, también un canal de correo por persona del equipo y los propietarios del proyecto |

Para aplicarlo, el custodio de la cuenta de facturación (necesita permisos sobre ella) completa `cuenta_facturacion`, `presupuesto_monto` y, si quiere, `correos_avisos` en `estado/terraform.tfvars`. Luego aplica con el proyecto de cuota que exige la API de presupuestos:

```bash
USER_PROJECT_OVERRIDE=true GOOGLE_BILLING_PROJECT=<proyecto> terraform -chdir=fase3/infra/terraform/estado apply
```

Si nadie con permisos de facturación puede aplicar Terraform, el presupuesto se crea a mano con los mismos valores en *Facturación → Presupuestos y alertas*, y la evidencia es la captura.

**Un presupuesto no apaga nada.** Solo manda correos, y los datos de costo llegan con horas de atraso. El control real es apagar las VMs cuando no se usan (sección 7). Hay una alternativa automática: Pub/Sub más una función que desvincule la facturación. Se descarta porque desvincular la facturación detiene todo el proyecto, también durante la calificación.

## 6. Cuotas y saldo

| Límite | Valor | Consecuencia |
|---|---|---|
| vCPU encendidas a la vez (prueba gratuita) | 8, sin aumento posible | La topología B usa las 8. No se puede agregar un nodo ni cambiar a un tipo más grande sin apagar otro |
| IP externas estáticas | 2 en uso (`t23-ip-control` y `t23-ip-borde`) | Las VMs de la Fase 2 deben estar borradas antes del primer `apply` |
| Almacenamiento gratis de Artifact Registry | 0.5 GB por cuenta de facturación | La limpieza automática mantiene el repositorio pequeño |
| Saldo de créditos | Se anota en H0 y se revisa cada día en *Facturación → Créditos* | Define `presupuesto_monto` |

## 7. Apagado diario y costos

Con la topología B, encendido cuesta unos 0.41 USD/h (unos 10 USD por día completo) y apagado unos 0.07 USD/h, por discos, IP y balanceador. Más detalle en la sección 9 de [plataforma-gcp.md](plataforma-gcp.md).

- **Al terminar cada sesión de trabajo**: `terraform apply -var encendido=false` y, al volver, `-var encendido=true`. Así el estado no queda en *drift* (no se usa la consola para apagar).
- **La IP del borde, la IP del control y los discos se conservan**, así que el dominio en sslip.io, los certificados y el kubeconfig siguen sirviendo al encender.
- **Durante la calificación** (31/12) todo queda encendido. Se revisa el saldo esa mañana.

## 8. Destrucción después de la calificación

Solo después de la calificación y con la evidencia ya guardada en el repositorio:

1. `terraform -chdir=fase3/infra/terraform/produccion destroy`: VMs, red, firewall, IP, balanceador, repositorio con sus imágenes, cuentas `t23-nodos` y `t23-jenkins`, pool y proveedor de identidad.
2. Vaciar el bucket del estado (`gcloud storage rm --recursive --all-versions gs://<bucket>/**`) y luego `terraform -chdir=fase3/infra/terraform/estado destroy`, que borra el bucket, el presupuesto y los canales de correo. Las APIs quedan habilitadas, y eso no cuesta.
3. Buscar residuos. Cada lista debe salir vacía:
   ```bash
   gcloud compute instances list; gcloud compute disks list; gcloud compute snapshots list
   gcloud compute addresses list; gcloud compute forwarding-rules list; gcloud compute target-pools list
   gcloud compute firewall-rules list --filter="name~^t23-"; gcloud compute routers list; gcloud compute networks list --filter="name~^t23-"
   gcloud artifacts repositories list --location=us-central1
   gcloud iam service-accounts list --filter="email~^t23-"
   gcloud storage buckets list
   gcloud billing budgets list --billing-account=<cuenta>
   ```
4. **Pool de identidad:** queda 30 días en la papelera (`gcloud iam workload-identity-pools list --location=global --show-deleted`). No cuesta, pero su id no se puede reusar en ese tiempo. Si hay que recrearlo antes, se cambia el prefijo o se restaura con `gcloud iam workload-identity-pools undelete`.
5. **Si el proyecto se creó solo para esta fase**, cerrarlo (`gcloud projects delete`) borra todo lo que haya quedado. Se puede recuperar durante 30 días.
