# Borde: Traefik, cert-manager y TLS (T14)

Publica el sitio en `https://ticketera.<dominio>` y el inicio de sesión en `https://auth.<dominio>`, con un certificado de Let's Encrypt que cert-manager emite y renueva solo. `<dominio>` es la salida `dominio` de Terraform (`<ip-del-borde-con-guiones>.sslip.io`). Todo lo demás (Grafana, Jenkins, MLflow, bases, Kafka y la consola de Keycloak) queda dentro del clúster y se usa con `kubectl port-forward`.

| Archivo | Qué es |
|---|---|
| [`traefik-valores.yaml`](traefik-valores.yaml) | Chart de Traefik 43.3.1 (Traefik v3.8.2): DaemonSet en los workers con hostPort, redirección a HTTPS y certificado por defecto |
| [`cert-manager-valores.yaml`](cert-manager-valores.yaml) | Chart de cert-manager v1.21.4, con sus CRD |
| `traefik-monitoreo.yaml`, `cert-manager-monitoreo.yaml` | ServiceMonitor para el Prometheus de Operación (se activan con `borde_monitoreo=true`) |
| [`respaldo-tls.sh`](respaldo-tls.sh) | Guarda y restaura el Secret del certificado (plan B si Let's Encrypt no puede emitir) |
| [`../ansible/roles/borde`](../ansible/roles/borde) | Rol que instala todo desde el control: Helm, charts, emisores, certificado, rutas y cliente de Keycloak |

## Cómo llega una petición

```
celular ──DNS──> sslip.io responde la IP del borde (ticketera.34-10-20-30.sslip.io -> 34.10.20.30)
celular ──443──> balanceador de red de GCP (t23-ip-borde, paso directo: no abre el TLS)
             ──> un worker sano, puerto 443 ──hostPort──> pod de Traefik de ese worker, puerto 8443
Traefik: abre el TLS con el certificado ticketera-tls, elige el Ingress por host y ruta
             ──> Service fachada (Envoy, gRPC-Web)  o  Service keycloak (/realms, /resources)
```

El balanceador pregunta cada 5 s a cada worker por `http://<worker>:8080/ping`. Un worker que falla 2 veces seguidas deja de recibir tráfico.

## Instalación

Va después de `sitio.yml` y `accesos.yml`. Las rutas apuntan a Services del namespace `plataforma` (Keycloak y la fachada, de T13). Si falta el namespace, el rol se detiene y lo dice. Si faltan los Services, el Ingress queda creado y Traefik responde 404 hasta que lleguen.

```bash
cd infra/ansible
export USUARIO_OS_LOGIN=<usuario de OS Login>
ansible-playbook borde.yml                                        # 1. certificado de staging
ansible-playbook borde.yml -e borde_emisor=letsencrypt-produccion  # 2. cuando staging funciona
KUBECONFIG=kubeconfig/plataforma.yaml ../borde/respaldo-tls.sh guardar   # 3. respaldo del certificado real
```

1. **Staging primero.** Su certificado no es de confianza (el navegador avisa), pero prueba toda la cadena: DNS, firewall, balanceador, Traefik y el reto ACME. Sus límites son mucho más altos.
2. **Producción.** Al cambiar el emisor, cert-manager ve que el Secret lo firmó otro emisor y pide un certificado nuevo.
3. **Respaldo.** Queda en `respaldo/ticketera-tls.json` (ignorado por Git, permisos 0600). Lleva la llave privada: no se comparte.

Cada corrida deja el borde como dice el código. La segunda corrida termina sin cambios.

Para que los tokens digan `https://auth.<dominio>` como emisor, Keycloak necesita su URL pública. En la Fase 2 la escribe [`direcciones.sh`](../../../fase2/infra/k8s/direcciones.sh), que ya acepta `https`:

```bash
URL_PUBLICA_KEYCLOAK=https://auth.<dominio> fase2/infra/k8s/direcciones.sh
kubectl -n plataforma rollout restart deployment/keycloak
```

Detrás de Traefik, Keycloak también necesita `KC_PROXY_HEADERS=xforwarded`, para saber que el usuario entró por HTTPS. En el ensayo, sin esa variable ni `KC_HOSTNAME`, Keycloak publicó `http://auth.<dominio>/realms/ticketera` como emisor; con ella, `https://`. Se agrega en su manifiesto (T13).

## Verificación

```bash
D=$(terraform -chdir=infra/terraform/produccion output -raw dominio)
kubectl -n borde get pods -o wide                       # un traefik por worker, ninguno en el control
kubectl -n borde get certificate                        # ticketera-tls READY True
curl -sI http://ticketera.$D/ | head -3                 # 301 hacia https://ticketera.$D/
openssl s_client -connect ticketera.$D:443 -servername ticketera.$D </dev/null 2>/dev/null \
  | openssl x509 -noout -subject -issuer -enddate       # emisor Let's Encrypt (o "(STAGING)")
curl -s https://auth.$D/realms/ticketera/.well-known/openid-configuration | grep -o '"issuer":"[^"]*"'
curl -s -o /dev/null -w '%{http_code}\n' https://auth.$D/admin/   # 404: la consola no es pública
```

## Decisiones

| Decisión | Por qué | Descartado |
|---|---|---|
| Traefik como DaemonSet en los workers, con **hostPort** | Corre sin root en 8000/8443; el nodo pasa 80→8000 y 443→8443 (plugin portmap de Calico). Un pod por worker, como pide el balanceador | `hostNetwork`: abrir 80 y 443 en la red del nodo exige root o capacidades en el binario, y el 9100 de métricas choca con node-exporter |
| Rollout de a un pod (`maxUnavailable: 1`, `maxSurge: 0`) | Dos pods de Traefik no caben en el mismo nodo: piden los mismos puertos | El valor del chart (`maxSurge: 1`), que dejaría el pod nuevo en Pending para siempre |
| Un certificado con los dos nombres, como certificado por defecto de Traefik (`tlsStore`) | Un solo Secret que respaldar y que diagnosticar. Sirve a los Ingress de cualquier namespace. Cada Ingress lista su host en `tls` sin `secretName`, para que `kubectl get ingress` muestre el 443 | Un Certificate por namespace: dos emisiones, dos Secret |
| Reto **HTTP-01** | sslip.io no deja crear registros TXT, que pide DNS-01. Tampoco hay certificados comodín | DNS-01 |
| Redirección a HTTPS con **prioridad 1**; el Ingress del reto va solo al entrypoint `web` | El reto nunca pasa por la redirección y no depende de que Let's Encrypt la siga. Los Ingress del sitio van solo a `websecure` | La prioridad por defecto de Traefik, que redirige también el reto |
| Staging antes de producción | Los ensayos no gastan el límite de producción | Probar directo en producción |
| Keycloak publica solo `/realms` y `/resources` | Es lo que usa el navegador para iniciar sesión. La consola `/admin` se usa por `port-forward` (recomendación de Keycloak) | Publicar todo Keycloak |
| Cliente web y Envoy en el **mismo host** (`ticketera.<dominio>`) | Las llamadas gRPC-Web son del mismo origen: no hace falta CORS en Envoy. Solo Keycloak (otro host) lleva `webOrigins` | Un host para la API |
| cert-manager v1.21.4 | Último parche de una versión que soporta y prueba Kubernetes 1.36. La 1.22.0 salió el 17/12 | v1.22.0 |
| Cuenta ACME sin correo | Let's Encrypt ya no manda avisos de vencimiento por correo. Así no hay datos personales en el clúster | Correo de un integrante |
| Traefik pide 50m/64Mi; cert-manager, 30m/160Mi en total | El borde no compite con las aplicaciones por memoria | Valores sin requests |

## Límites de Let's Encrypt

- **Mismo conjunto de nombres:** 5 certificados seguidos. Después se recupera 1 cada 34 horas. Cada vez que se borra el Secret, cert-manager pide uno nuevo y gasta uno.
- **Dominio registrado:** sslip.io no está en la Public Suffix List, así que todos sus usuarios comparten un límite, que Let's Encrypt le subió a 250.000 certificados por semana. Si aun así se alcanza (`kubectl describe order` dice `rateLimited`), el plan B es nip.io con el mismo formato: `ansible-playbook borde.yml -e dominio=<ip-con-guiones>.nip.io`. Después hay que volver a correr `direcciones.sh` con la URL nueva.
- **Vigencia:** 90 días hasta el 10 de febrero de 2027, cuando el valor por defecto pasa a 64 días. cert-manager renueva a los dos tercios, sin intervención.

## Diagnóstico

**Secret del certificado borrado.** El navegador avisa que el sitio no es seguro. `openssl s_client` muestra `TRAEFIK DEFAULT CERT`: Traefik volvió a su certificado autofirmado.

```bash
kubectl -n borde get certificate                     # READY False mientras pide uno nuevo
kubectl -n borde describe certificate ticketera-tls  # eventos: "Issuing certificate as Secret does not exist"
kubectl -n borde get certificaterequest,order,challenge
```

cert-manager pide otro solo; en uno o dos minutos vuelve `READY True` (en el ensayo, 21 s). Si la orden falla (límite, reto que no llega o Let's Encrypt caído), se restaura el respaldo, que no gasta emisiones:

```bash
infra/borde/respaldo-tls.sh restaurar
```

**Una emisión falló y cert-manager no reintenta.** Después de un fallo, cert-manager espera antes de volver a intentar: 1 hora la primera vez, y el doble cada vez siguiente. `kubectl -n borde get certificate ticketera-tls -o yaml` muestra `failedIssuanceAttempts` y `lastFailureTime`. Corregida la causa (por ejemplo, el puerto 80 que cerró el drift), se fuerza el reintento sin esperar, como hace `cmctl renew`:

```bash
I=$(kubectl -n borde get certificate ticketera-tls -o jsonpath='{.status.conditions[*].type}' | tr ' ' '\n' | grep -n '^Issuing$' | cut -d: -f1)
I=$(( ${I:-0} - 1 ))   # posición de la condición Issuing; -1 si todavía no existe
if [ "$I" -ge 0 ]; then OP="{\"op\":\"replace\",\"path\":\"/status/conditions/$I\""; else OP="{\"op\":\"add\",\"path\":\"/status/conditions/-\""; fi
kubectl -n borde patch certificate ticketera-tls --subresource=status --type=json \
  -p "[$OP,\"value\":{\"type\":\"Issuing\",\"status\":\"True\",\"reason\":\"ManuallyTriggered\",\"message\":\"Renovacion manual\",\"lastTransitionTime\":\"$(date -u +%FT%TZ)\"}}]"
```

Si el error dice `accountDoesNotExist`, la cuenta ACME del emisor ya no existe: se borra su Secret (`kubectl -n cert-manager delete secret letsencrypt-produccion-cuenta`) y el ClusterIssuer se registra de nuevo. El estado `Ready` del ClusterIssuer no lo detecta.

**El reto ACME no pasa** (`challenge` en `pending` o `invalid`). Se sigue la cadena `Certificate → CertificateRequest → Order → Challenge` con `kubectl describe`. Las causas, de la más probable a la menos:

1. El puerto 80 cerrado en el firewall: drift, se ve con `terraform plan` y se corrige con `apply`.
2. Ningún worker sano en el balanceador: `/ping` en 8080, regla `t23-salud`.
3. El Ingress del reto no está en el entrypoint `web`.
4. El DNS: `dig +short ticketera.<dominio>` debe dar la IP del borde.

**Redirect de Keycloak cambiado.** Al iniciar sesión, Keycloak muestra "Invalid parameter: redirect_uri" y no vuelve al sitio. La lista de redirecciones del cliente `ticketera-web` ya no coincide con la del código. Se corrige volviendo a ejecutar `ansible-playbook borde.yml`: la tarea "Devolver redirecciones y orígenes a los del sitio" la deja como en [`defaults/main.yml`](../ansible/roles/borde/defaults/main.yml) (`borde_keycloak`).

**Worker apagado.** El sitio sigue respondiendo: el health check saca al worker en unos 10 s y los otros dos atienden.
- `kubectl get nodes`: el worker aparece `NotReady`.
- Su pod de Traefik sigue asignado a ese nodo, sin estar listo: un DaemonSet no se mueve a otro nodo.
- Al encender la VM (`terraform apply` si se apagó desde la consola), el pod vuelve a responder `/ping` y el balanceador lo reincorpora.

**Control apagado.** Traefik sigue sirviendo con lo que ya tiene cargado. No se pueden cambiar rutas ni renovar certificados hasta que vuelva.

## Lo que falta y de quién depende

- **Rutas del cliente web y la decisión gRPC-Web o JSON (Aplicación, E7).** Se agregan en `borde_rutas`, junto con las redirecciones exactas de `borde_keycloak`.
- **Envoy.** Para el navegador, la fachada necesita el filtro `envoy.filters.http.grpc_web`. Su listener ya acepta HTTP/1.1 (`codec_type: AUTO`), que es como le habla Traefik.
- **Keycloak (T13).** Necesita `KC_PROXY_HEADERS=xforwarded`, y quitar el NodePort 30180 de la Fase 2.
- **Métricas (Operación).** `borde_monitoreo=true` cuando exista kube-prometheus-stack.
- **Ensayo en GCP (T15).** Falta probar en GCP la emisión real, el borrado del Secret y el apagado de un worker.

## Pruebas

```bash
infra/borde/probar.sh   # pruebas de respaldo-tls.sh con un kubectl falso, shellcheck y render de los charts si hay helm
```

**Ensayo local (21/12/2026).** Clúster temporal de kind (Kubernetes v1.37.0, un control con taint y un worker). Pebble, el servidor ACME de pruebas de Let's Encrypt, valida el reto HTTP-01 de verdad y emite certificados de 10 minutos. `borde.yml` corrió desde un contenedor Ubuntu 24.04 con ansible-core 2.16:

| Prueba | Resultado |
|---|---|
| Primera corrida / segunda | `changed=15` / `changed=0`; las releases de Helm siguen en la revisión 1 después de 10 corridas |
| Desde fuera | HTTP da 301 a HTTPS; el certificado lleva los dos nombres; la fachada y `/realms` responden 200; `/admin` y `/` dan 404; `:8080/ping` da 200 |
| Pod Security | Traefik solo en el worker (`borde`, privileged); cert-manager admitido en `restricted` |
| Secret borrado | A los 2 s Traefik sirve `TRAEFIK DEFAULT CERT`; a los 21 s hay certificado nuevo, sin intervención |
| Servidor ACME caído y Secret borrado | La orden queda pendiente; `respaldo-tls.sh restaurar` devuelve el mismo certificado (mismo serial) y `READY True` en 5 s |
| Renovación | Empieza a la hora de `renewalTime` (2/3 de la vida del certificado), sin intervención; Traefik sirve el nuevo sin reiniciarse |
| Emisión fallida | cert-manager espera antes de reintentar; el reintento forzado (comando de "Diagnóstico") emite enseguida |
| Ruta quitada de `borde_rutas` | El Ingress se borra; al volver a la lista, se recrea |
| Redirect de Keycloak cambiado a mano | El login da 400 `Invalid parameter: redirect_uri`; `borde.yml` lo devuelve (`changed=1`) y el login vuelve a mostrar el formulario |
| `KC_PROXY_HEADERS` | Sin la variable, Keycloak publica `http://` como emisor; con ella, `https://` |

Falta en GCP (T15): Let's Encrypt real, el balanceador con tres workers y el apagado de una VM.
