# Contratos de entrega e instrumentación

Aquí está lo que el pipeline de producción y la observabilidad necesitan de cada servicio: qué métricas expone, cómo se llaman las imágenes, en qué orden se instalan los releases y qué falta. Todo sale del código de este repositorio. Lo que todavía no existe aparece como **pendiente**.

## 1. Servicios y endpoints internos

| Servicio | Release y namespace | gRPC | Métricas | Ruta de métricas |
|---|---|---|---|---|
| Monolito | `monolito`, `aplicacion` | `monolito-pods.aplicacion:9090` | 8081 | `/actuator/prometheus` |
| Inventario | `inventario`, `aplicacion` | `inventario-pods.aplicacion:9090` (con JWT) y `:9091` (interno, solo desde el monolito) | 8081 | `/actuator/prometheus` |
| Pagos | `pagos`, `aplicacion` | `pagos-pods.aplicacion:9090`, solo desde el monolito | 8081 | `/metrics` |
| Fachada (Envoy) | `fachada`, `plataforma` | `fachada.plataforma:8080` (gRPC y gRPC-Web) | 9902 | `/stats/prometheus` |
| Cliente web | `cliente-web`, `aplicacion` | HTTP en `cliente-web.aplicacion:8080` | no tiene | |
| Detector | `detector`, `aplicacion` | no tiene | 8081 | `/metrics`, salud en `/health/liveness` y `/health/readiness` |

Dependencias que usan los servicios. Sus direcciones salen del ConfigMap `plataforma-direcciones` en `aplicacion`:

| Dependencia | Dirección |
|---|---|
| PostgreSQL (primario de CloudNativePG) | `postgres-rw.datos:5432` |
| Redis | `redis.datos:6379` |
| Kafka | `ticketera-kafka-bootstrap.plataforma:9092` |
| Schema Registry | `schema-registry.plataforma:8081` |
| Keycloak | `keycloak.plataforma:8080` (JWKS); métricas y salud en 9000 |
| MLflow | `mlflow.plataforma:5000` |
| Prometheus (lo lee el detector) | `monitoreo-kube-prometheus-prometheus.observabilidad:9090` |

## 2. Métricas por servicio

Todas las recoge un ServiceMonitor que crea `ticketera-lib`. Ese ServiceMonitor solo aparece si el clúster tiene `monitoring.coreos.com/v1` y agrega dos etiquetas: `servicio` (de `app.kubernetes.io/name`) y `nodo`.

### Monolito e Inventario (Java)

| Métrica | Tipo | Etiquetas |
|---|---|---|
| `grpc_server_handled_total` | contador | `grpc_service`, `grpc_method`, `grpc_code` |
| `grpc_server_handling_seconds_bucket` | histograma | `grpc_service`, `grpc_method`; cortes 5 ms, 10 ms, 25 ms, 50 ms, 100 ms, 250 ms, 500 ms, 1 s, 2,5 s, 5 s y 10 s |
| `ticketera_asientos_vendidos_total` | contador | |
| `ticketera_asientos_disponibles` | medidor | `evento_id`; solo Inventario |
| `ticketera_asientos_reservados` | medidor | `evento_id`; solo Inventario |
| `ticketera_boletos_validados_total` | contador | `resultado`: `aceptado`, `repetido`, `ya_usado`, `otro_evento` o `no_reconocido`; solo el monolito |
| `ticketera_saga_consumidor_lote*` y `ticketera_saga_consumidor_lotes_recortados*` | resumen y contador | lote del consumidor de la saga |
| `ticketera_resiliencia_entrada_rechazos*`, `_activas`, `_limite` | contador y medidores | límite de concurrencia de la entrada |
| `ticketera_resiliencia_bulkhead_rechazos*` | contador | |

`grpc_code` usa los nombres de Go (`OK`, `Canceled`, `Unknown`, `InvalidArgument`, `DeadlineExceeded`, `NotFound` y así), los mismos que Pagos. Así una sola consulta sirve para los tres servicios.

Los nombres con `*` vienen de Micrometer. Prometheus los recibe con puntos cambiados por guiones bajos y con el sufijo de su tipo (`_total`, `_count`, `_sum`). El sufijo exacto se confirma en `/actuator/prometheus` de un pod: **pendiente** de revisar en el clúster.

### Pagos (Go)

| Métrica | Tipo | Etiquetas |
|---|---|---|
| `grpc_server_handled_total` y `grpc_server_handling_seconds_bucket` | contador e histograma | `grpc_service`, `grpc_method`, `grpc_code`, `grpc_type` |
| `ticketera_pagos_cobros_total` | contador | `resultado`: `aprobado`, `rechazado` o `pendiente` |
| `ticketera_pagos_reversiones_total` | contador | `resultado`: `revertido` o `sin_pago_aprobado` |
| `ticketera_pagos_fallas_simuladas_total` | contador | |
| `ticketera_pagos_aprobados_tarde_total` | contador | |
| `ticketera_outbox_pendientes` | medidor | |
| `ticketera_outbox_publicados_total` | contador | `topico`: `pago-aprobado` o `pago-rechazado` |

### Detector

| Métrica | Tipo | Etiquetas |
|---|---|---|
| `ticketera_anomalia_puntaje` | medidor | `objetivo` (el servicio vigilado) |
| `ticketera_anomalia_umbral` | medidor | `objetivo` |
| `ticketera_anomalia_contribucion` | medidor | `objetivo`, `senal` |
| `ticketera_anomalia_lecturas_total` | contador | `objetivo`, `resultado` |
| `ticketera_anomalia_ultima_consulta_segundos` | medidor | hora Unix de la última consulta correcta a Prometheus |
| `ticketera_anomalia_modelo` | medidor (siempre 1) | `version`, `origen`, `arboles` y otros parámetros del modelo |

### Fachada, Kafka y resto

| Componente | Métricas | Estado |
|---|---|---|
| Envoy | `envoy_cluster_upstream_rq_total`, `envoy_cluster_upstream_rq_time_bucket`, `envoy_cluster_upstream_rq_pending_overflow` | existe |
| Kafka | `kafka_consumergroup_lag` (métricas extra de Strimzi). La saga consume con `consumergroup="ordenes-saga"`. Un valor −1 significa que todavía no hay offset confirmado, así que conviene `clamp_min(..., 0)` | existe |
| Traefik (9100) y cert-manager | solo con `borde_monitoreo=true` | depende de la instalación |
| PostgreSQL (9187, PodMonitor) | solo con `dependencias_monitoreo=true` | depende de la instalación |
| Keycloak (9000) | expone métricas, pero no tiene ServiceMonitor | **pendiente** |
| Redis | no tiene exportador | **pendiente** |
| Cliente web | no expone métricas | no aplica |

### Etiquetas permitidas

Solo se usan `servicio`, `resultado`, `topico` y `evento_id`, más las de gRPC y las de cada tabla. Nunca se pone un id por petición: ni de orden, ni de boleto, ni de usuario, ni de correlación. Cada valor distinto crea una serie nueva en Prometheus.

## 3. Dashboards y datasources

| Elemento | UID | Estado |
|---|---|---|
| Datasource Prometheus | `prometheus` | lo usan los dashboards de la Fase 2 |
| Datasource Loki | `loki` | propuesto, igual que en la Práctica 6 |
| Datasource Jaeger | `jaeger` | propuesto |
| Datasource Alertmanager | `alertmanager` | propuesto |
| Dashboard de negocio | `ticketera-negocio` | existe (`fase2/infra/observabilidad/dashboards/negocio.json`) |
| Dashboard técnico | `ticketera-tecnico` | existe (`fase2/infra/observabilidad/dashboards/tecnico.json`) |
| Dashboard del detector | `ticketera-anomalias` | propuesto, **pendiente** |
| Dashboard de entrega | `ticketera-entrega` | propuesto, **pendiente** |

Los UID se fijan en el JSON y en el aprovisionamiento de los datasources. Si cambian, los enlaces entre dashboards se rompen.

## 4. Registros y trazas

- **Registros:** JSON en la salida estándar. Java usa el formato de logstash y Go usa `slog`. La correlación viaja en la cabecera `x-correlation-id`. En el monolito y en Inventario cada línea escrita dentro de un span lleva además `trace_id`, `span_id` y `service`.
- **Trazas:** OTLP por gRPC a `http://otel-collector.observabilidad:4317`. La variable va en `fase3/infra/jenkins/valores/<servicio>.yaml`, junto con `OTEL_RESOURCE_ATTRIBUTES=deployment.environment.name=produccion`. Muestreo `parentbased_traceidratio` al 100 %. Si el Collector no responde, el exportador reintenta el lote unos segundos en otro hilo y después lo descarta; el servicio sigue atendiendo igual.
- **Kafka:** cada mensaje lleva `traceparent` además de `x-correlation-id` y `eventId`. El publicador de la Outbox abre un span `send <tópico>` (PRODUCER) y la Saga abre `process <tópico>` (CONSUMER).
- **Outbox:** el traceparent de la operación que escribe el evento se guarda en `<esquema>.outbox_trazas (evento_id, traceparent)`, una tabla por esquema (`ordenes`, `inventario`, `pagos`, `notificaciones`). Las columnas de `<esquema>.outbox` no cambian. La fila se borra al publicar. Un evento sin fila ahí se publica igual, pero empieza una traza nueva.
- **Tareas de la Saga:** el cobro no lo pide `CrearOrden` sino la tarea `pedirCobros`, que corre cada segundo. Por eso el traceparent de `CrearOrden` también se guarda en `ordenes.trazas_de_orden (orden_id, traceparent)`, y cada tarea abre un span INTERNAL (`pedirCobros`, `retomarDetenidas`, `liberarPendientes`) hijo de esa traza. La fila se borra solo si se borra la orden.

| Servicio | `OTEL_SERVICE_NAME` | `OTEL_EXPORTER_OTLP_ENDPOINT` | Estado |
|---|---|---|---|
| Pagos | `pagos` (valor por defecto del código) | `valores/pagos.yaml` | traza por gRPC y Kafka (`pagos.outbox_trazas`) |
| Monolito | `monolito` (valor por defecto del código) | `valores/monolito.yaml` | spans de servidor y de cliente gRPC (hacia Pagos e Inventario), envío desde cuatro outbox y consumo de la Saga |
| Inventario | `inventario` (valor por defecto del código) | `valores/inventario.yaml` | spans de servidor en los dos puertos (9090 y el interno 9091) y envío desde `inventario.outbox` |
| Detector | `detector` (propuesto) | no existe | **pendiente**, no está en la ruta de compra |
| Fachada | `fachada` (propuesto) | Envoy necesita su propio bloque de trazas en `envoy.yaml` | **pendiente** |
| Cliente web | no aplica | no aplica | manda `traceparent` en cada llamada |

Las sondas de salud y la reflexión de gRPC no abren spans. Mientras el Collector no esté instalado, los tres servicios intentan exportar, fallan y siguen; Pagos lo anota en el log como WARN.

Una compra queda en una sola traza: `CrearOrden` en el monolito (con `ObtenerReservaVigente` hacia Inventario y `send orden-creada`) → `pedirCobros` → `CobrarOrden` en Pagos → `send pago-aprobado` desde `pagos.outbox` → `process pago-aprobado` en la Saga → `ConfirmarReserva` en el puerto interno de Inventario y `send boleto-emitido` desde `notificaciones.outbox`. `ReservarAsiento` y `send reserva-creada` quedan en la misma traza solo si el cliente manda el mismo `traceparent` en las dos llamadas; si no, cada llamada empieza la suya.

## 5. Imágenes

Las cinco van a `repositorio_imagenes` (salida de Terraform, `us-central1-docker.pkg.dev/<proyecto>/t23-imagenes`). Cada una se llama `ticketera-<servicio>` y lleva como etiqueta los primeros 12 caracteres del SHA del commit. El repositorio no deja reescribir una etiqueta.

| Imagen | Contexto | Dockerfile | Pruebas dentro del Dockerfile |
|---|---|---|---|
| `ticketera-monolito` | `fase2/` | `fase2/monolito/Dockerfile` | no (`-DskipTests`); las corre la etapa de pruebas |
| `ticketera-inventario` | `fase2/` | `fase2/servicios/inventario/Dockerfile` | no; las corre la etapa de pruebas |
| `ticketera-pagos` | `fase2/` | `fase2/servicios/pagos/Dockerfile` | no; las corre la etapa de pruebas |
| `ticketera-cliente-web` | `fase3/cliente-web` | `fase3/cliente-web/Dockerfile` | sí (`npm run probar`) |
| `ticketera-detector` | `fase3/detector` | `fase3/detector/Dockerfile` | sí (`mvn package`) |

La fachada usa la imagen pública `docker.io/envoyproxy/envoy:distroless-v1.40.2` y no se construye.

## 6. Orden de releases

1. `pagos`, `inventario` y `monolito`. Sus migraciones solo agregan cosas. El monolito va último porque con destino `grpc` llama a los otros dos.
2. `fachada`.
3. `cliente-web`. El borde (`borde.yml`) se aplica aparte, con Ansible.
4. `detector`. Sus sondas no dependen de Prometheus, así que se instala aunque Prometheus todavía no exista. Puntúa recién cuando hay métricas.

Para volver atrás se hace `helm rollback` en el orden contrario. El pipeline lo hace solo (`fase3/infra/jenkins/desplegar.sh`).

## 7. Brechas

| Brecha | Dónde se arregla |
|---|---|
| Collector de OpenTelemetry, Loki, Jaeger y Alertmanager no están en el repositorio | Observabilidad de la Fase 3 |
| Keycloak sin ServiceMonitor y Redis sin exportador | dependencias de la Fase 3 |
| Los dashboards `ticketera-anomalias` y `ticketera-entrega` no existen | observabilidad |
| Los charts de `cliente-web` y `detector` apuntan a `fase2/charts/ticketera-lib` con una ruta fija | `Chart.yaml` de cada uno |
| La Fase 2 dejó tres valores solo en su clúster, puestos con `--set` durante el corte: `TICKETERA_PAGOS_DESTINO=grpc` y `TICKETERA_INVENTARIO_DESTINO=grpc` en el monolito, y las rutas `obtenerDisponibilidad` y `reservarAsiento` hacia `inventario` en la fachada | ahora están en `fase3/infra/jenkins/valores/` |
| Los charts todavía piden el Secret `registro-imagenes`, que en la Fase 3 no existe porque los nodos descargan con el plugin de credenciales del kubelet | `valores/` lo deja vacío |
