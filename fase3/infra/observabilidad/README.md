# Observabilidad de producción

Métricas, logs y trazas del clúster de GCP en el namespace `observabilidad`. Todo se instala con Helm y versiones fijas, desde el nodo de control, con [`instalar.sh`](instalar.sh).

| Archivo | Para qué |
|---|---|
| [`instalar.sh`](instalar.sh) | Instala o actualiza todo el stack. Se puede correr varias veces |
| [`versiones.env`](versiones.env) | Versión fija de cada chart |
| [`valores/`](valores/) | Valores de cada chart: `kube-prometheus-stack`, `loki`, `alloy`, `otel-collector` y `jaeger` |
| [`alloy/config.alloy`](alloy/config.alloy) | Qué logs lee Alloy y qué etiquetas y metadatos les pone |
| [`grafana/datasources.yaml`](grafana/datasources.yaml) | Data sources de Grafana con UID fijos y los saltos entre señales |
| [`observabilidad.env.ejemplo`](observabilidad.env.ejemplo) | Plantilla sin valores del archivo de la instalación |
| [`validar.sh`](validar.sh) | Revisión sin clúster: `helm template`, kubeconform, suma de CPU, Alloy, Collector, promtool, amtool y jq |
| [`probar.sh`](probar.sh) | Pruebas de `instalar.sh` con `kubectl` y `helm` falsos |

De la Fase 2 se usan sin copiarlos `fase2/infra/observabilidad/podmonitor-kafka.yaml` y los dashboards `fase2/infra/observabilidad/dashboards` (técnico y de negocio).

## Qué se instala

| Release | Chart | Versión del chart | Qué trae |
|---|---|---|---|
| `monitoreo` | kube-prometheus-stack | 96.9.5 | Prometheus, Alertmanager, el operador, kube-state-metrics, node-exporter y Grafana 13.4.1 |
| `loki` | loki | 7.8.0 | Loki 3.6 en un solo pod (SingleBinary), con disco local de 4 GiB y 72 h de retención |
| `alloy` | alloy | 1.17.0 | Alloy v1.23 como DaemonSet: lee los logs de los pods de su nodo y los manda a Loki |
| `otel-collector` | opentelemetry-collector | 0.185.0 | Collector 0.167 que recibe OTLP/gRPC en `otel-collector.observabilidad:4317` y lo pasa a Jaeger |
| `jaeger` | jaeger | 4.13.1 | Jaeger 2.20 en memoria, con hasta 20 000 trazas |

Jaeger va en la 2.20 a propósito: desde la 2.21 Jaeger ya no atiende `/api/services` y el data source de Grafana no puede listar servicios.

Prometheus toma los ServiceMonitor, PodMonitor, PrometheusRule y ScrapeConfig de **todos** los namespaces, no solo los del release (`*SelectorNilUsesHelmValues: false`). Así entran los de los servicios, Kafka, PostgreSQL, Traefik y cert-manager sin etiquetas especiales.

## Cómo viajan las señales

- **Métricas.** Cada servicio expone `/metrics` y su chart crea un ServiceMonitor que agrega las etiquetas `servicio` y `nodo`. Prometheus guarda 3 días.
- **Logs.** Los servicios escriben JSON en la salida estándar. Alloy lee los archivos de `/var/log/pods` de los namespaces `aplicacion`, `plataforma`, `datos`, `borde` y `observabilidad`, y deja:
  - como **etiquetas**: `namespace`, `app` (de `app.kubernetes.io/name`, igual que `servicio` en las métricas) y `level` (`INFO`, `WARN`, `ERROR`);
  - como **metadatos estructurados**: `correlation_id`, `trace_id` y `span_id`. No son etiquetas porque cada compra tiene un valor distinto y llenarían el índice de Loki.
- **Trazas.** Los servicios mandan OTLP/gRPC al Collector y el Collector las pasa a Jaeger. Si Jaeger no responde, el Collector guarda un rato en su cola y reintenta.

Consultas útiles en Grafana, en Explore con Loki:

```logql
{namespace="aplicacion"} | correlation_id="compra-123"            # todas las líneas de una compra
{namespace="aplicacion", app="monolito", level="ERROR"}           # errores del monolito
{namespace="aplicacion"} | trace_id="4bf92f3577b34da6a3ce929d0e0e4736"
```

### Saltos entre señales

| Desde | Hacia | Cómo |
|---|---|---|
| Métrica (Prometheus) | Logs | Correlación "Logs del servicio" y "Errores del servicio" sobre el campo `servicio` |
| Log (Loki) | Traza | Campo derivado `trace_id`, tomado del metadato o de la línea JSON |
| Traza (Jaeger) | Logs | `tracesToLogsV2`: busca en Loki el `trace_id` del span, 5 minutos antes y después |

Los UID de los data sources son fijos (`prometheus`, `loki`, `jaeger`, `alertmanager`), así los dashboards no dependen de nombres.

## Instalación

Antes hace falta:

- El clúster con el namespace `observabilidad`, que crean `sitio.yml` y `dependencias.yml` (nivel `privileged`, porque node-exporter y Alloy leen el disco del nodo).
- `kubectl` con permisos de administrador y Helm, en el nodo de control, con salida a internet para bajar los charts.

```bash
cp fase3/infra/observabilidad/observabilidad.env.ejemplo fase3/infra/observabilidad/observabilidad.env   # Git lo ignora
# completar GRAFANA_ADMIN_CONTRASENA (obligatoria, sin espacios); el script no la inventa
fase3/infra/observabilidad/instalar.sh
```

El script revisa el archivo antes de tocar el clúster. Si falta un dato, dice cuál y termina sin mostrar valores. Después instala en este orden:

1. Secret `grafana-admin`. Si ya existe se conserva; con `--rotar` se reemplaza y Grafana se reinicia para tomarlo.
2. Si existe `alertmanager/`, los Secrets del correo: `alertmanager-correo` con la contraseña de aplicación y `alertmanager-ticketera` con la configuración. Los datos `CORREO_*` también van en `observabilidad.env`, y la plantilla está en esa carpeta. Si falta uno, el script termina antes de tocar el clúster.
3. `monitoreo` (kube-prometheus-stack, con sus CRD), los data sources, `loki`, el ConfigMap `alloy-config`, `alloy`, `jaeger` y `otel-collector`. Cada release con `--wait`.
4. El PodMonitor de Kafka y los dashboards de la Fase 2.
5. Si existen, `reglas/` y `dashboards/` con `kubectl apply -k`.

Volver a correrlo no cambia nada si nada cambió en el repo.

### Antes del primer despliegue del pipeline

**Este stack se instala antes del primer despliegue del pipeline.** El chart común de los servicios (`fase2/charts/ticketera-lib`) solo crea el ServiceMonitor si el clúster ya tiene el CRD `monitoring.coreos.com/v1`. `fase3/infra/jenkins/desplegar.sh` pasa `--api-versions` solo a `helm template`, para revisar el render, y no a `helm upgrade`. Por eso, en el despliegue de verdad, Helm le pregunta al clúster.

Si los servicios ya se desplegaron antes que el stack, no tienen ServiceMonitor y Prometheus no los ve. Se arregla volviendo a correr el pipeline en `develop`, o el último build con "Build Now". Se puede revisar así:

```bash
kubectl -n aplicacion get servicemonitor             # monolito, inventario, pagos, fachada, cliente-web y detector
```

### Monitoreo de la plataforma

Los monitores de PostgreSQL, Traefik y cert-manager ya están en la plataforma. Se activan cuando existe este stack:

```bash
cd fase3/infra/ansible
ansible-playbook dependencias.yml --tags monitoreo -e dependencias_monitoreo=true   # PodMonitor de PostgreSQL (CloudNativePG)
ansible-playbook borde.yml -e borde_monitoreo=true                                 # ServiceMonitor de Traefik y cert-manager
```

| Origen | Monitor | Archivo | Métricas que usan las alertas |
|---|---|---|---|
| Kafka (Strimzi) | PodMonitor `kafka` | `fase2/infra/observabilidad/podmonitor-kafka.yaml`, lo aplica `instalar.sh` | `kafka_consumergroup_lag` |
| PostgreSQL | PodMonitor `postgres` | `fase3/infra/dependencias/monitoreo/podmonitor-postgres.yaml` | `cnpg_collector_up` |
| Traefik | ServiceMonitor del chart | `fase3/infra/borde/traefik-monitoreo.yaml` | `traefik_router_requests_total` |
| cert-manager | ServiceMonitor del chart | `fase3/infra/borde/cert-manager-monitoreo.yaml` | `certmanager_certificate_ready_status` |

### Entrar

```bash
kubectl -n observabilidad port-forward svc/monitoreo-grafana 3000:80                       # usuario y contraseña de observabilidad.env
kubectl -n observabilidad port-forward svc/monitoreo-kube-prometheus-prometheus 9090:9090
kubectl -n observabilidad port-forward svc/monitoreo-kube-prometheus-alertmanager 9093:9093
kubectl -n observabilidad port-forward svc/jaeger 16686:16686
```

## Recursos

El límite para todo el stack es 500m de CPU pedida. `validar.sh` suma los requests de los manifiestos renderizados y falla si se pasa. Los DaemonSet cuentan una vez por nodo: node-exporter va en los 4 nodos y Alloy solo en los 3 workers.

| Componente | Pods | CPU pedida | Memoria pedida | Límite de memoria |
|---|---|---|---|---|
| Prometheus (con su config-reloader) | 1 | 125m | 792 Mi | 1,5 Gi |
| Loki | 1 | 60m | 256 Mi | 768 Mi |
| Alloy | 3 | 48m (16m c/u) | 336 Mi | 768 Mi |
| Grafana (con sus dos sidecars) | 1 | 40m | 320 Mi | 640 Mi |
| node-exporter | 4 | 40m (10m c/u) | 128 Mi | 256 Mi |
| Jaeger | 1 | 25m | 96 Mi | 384 Mi |
| OTel Collector | 1 | 25m | 64 Mi | 200 Mi |
| Operador de Prometheus | 1 | 20m | 96 Mi | 256 Mi |
| Alertmanager (con su config-reloader) | 1 | 15m | 72 Mi | 128 Mi |
| kube-state-metrics | 1 | 10m | 64 Mi | 192 Mi |
| **Total** | 15 | **408m** | **≈2,2 Gi** | ≈5 Gi |

Los workers son `e2-highmem-2` (2 vCPU y 16 GB). Ningún componente tiene `nodeSelector` propio. Solo quedan los `kubernetes.io/os: linux` que el chart de kube-prometheus-stack pone por defecto, y todos los nodos los cumplen. Los discos (Prometheus 8 Gi, Loki 4 Gi, Alertmanager 1 Gi) son `local-path`: si se pierde el nodo donde están, se pierde la historia, pero no el servicio.

## Revisión sin clúster

```bash
fase3/infra/observabilidad/probar.sh    # pruebas de instalar.sh, bash -n y shellcheck
fase3/infra/observabilidad/validar.sh   # baja los charts; con CHARTS=<carpeta> usa copias locales
```

`validar.sh` usa Docker para kubeconform, Alloy, el Collector, promtool y amtool, y necesita internet para el catálogo de esquemas de los CRD.

## Fallas

**Grafana no muestra datos de Loki o Jaeger.** En Connections → Data sources, el botón "Save & test" de cada uno dice qué falla. Si Jaeger dice que no puede listar servicios, se revisa que la imagen siga en la 2.20: `kubectl -n observabilidad get deploy jaeger -o jsonpath='{..image}'`.

**Un servicio no aparece en Prometheus.** En Status → Targets no está su ServiceMonitor: falta el paso de "Antes del primer despliegue del pipeline".

**No llegan logs.** `kubectl -n observabilidad logs ds/alloy` muestra si Alloy no puede escribir en Loki. Con `kubectl -n observabilidad port-forward ds/alloy 12345` se ve el estado de cada componente en `http://localhost:12345`.

**No llegan trazas.** Los servicios siguen funcionando sin el Collector. `kubectl -n observabilidad logs deploy/otel-collector` muestra si recibe spans y si puede mandarlos a Jaeger. Jaeger guarda en memoria: al reiniciarse se pierden las trazas anteriores.
