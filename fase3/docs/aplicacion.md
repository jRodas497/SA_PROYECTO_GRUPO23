# Aplicación en la Fase 3: qué expone y qué necesita (T17–T24)

Contrato de Aplicación con Operación y Plataforma: cliente web, boletos con QR y detector de anomalías. Las guías de uso están en el [README del cliente](../cliente-web/README.md) y en el [del detector](../detector/README.md).

![Contenedores (C4 nivel 2)](diagramas/c4-contenedores.png)

Fuente editable: [`diagramas/c4-contenedores.drawio`](diagramas/c4-contenedores.drawio). En verde, lo que agregó Aplicación. Los contenedores de observación los instala Operación.

## Componentes

| Release | Namespace | Chart | Imagen | Puerto | Salud |
|---|---|---|---|---|---|
| `cliente-web` | `aplicacion` | [`charts/cliente-web`](../charts/cliente-web/values.yaml) | `ticketera-cliente-web` | 8080 HTTP | `/salud` |
| `detector` | `aplicacion` | [`charts/detector`](../charts/detector/values.yaml) | `ticketera-detector` | 8081 HTTP | `/health/liveness`, `/health/readiness` |

Los dos corren sin root, con la raíz de solo lectura, y cumplen el nivel `restricted` del namespace. Dependen de la librería `fase2/charts/ticketera-lib`: antes de instalar, `helm dependency build`.

Los cambios de los servicios van en `fase2/`, donde está su código, y no en una copia. La etiqueta `v2.0.0` conserva la Fase 2 entregada.

## Para Plataforma

- **Rutas públicas** (host `ticketera.<dominio>`): `/ticketera.v1.CatalogoService`, `InventarioService`, `OrdenesService` y `BoletosService` a la fachada; el resto a `cliente-web:8080`. Ya están en [`borde_rutas`](../infra/ansible/roles/borde/defaults/main.yml).
- **Fachada:** chart 0.2.0, con gRPC-Web y la ruta `ValidarBoleto` ([ADR-021](adr/ADR-021-puente-grpc-web.md)). Hay que actualizar el release antes de publicar el cliente.
- **Keycloak:** redirección exacta `https://ticketera.<dominio>/` y origen `https://ticketera.<dominio>`, como ya las configura `borde.yml`. El cliente `ticketera-web` no cambia.
- **ConfigMap `plataforma-direcciones`:** el cliente usa `TICKETERA_SEGURIDAD_EMISOR` y el detector `MLFLOW_TRACKING_URI`.
- **MLflow:** el detector lo consulta solo al arrancar. Si no responde, usa el modelo que trae su imagen.
- **Memoria de MLflow, por revisar:** en una prueba local, MLflow 3.18.2 con un solo proceso y su ejecutor de trabajos activo pasó de 1,1 GiB; el manifiesto lo limita a 1 GiB. Con `MLFLOW_SERVER_ENABLE_JOB_EXECUTION=false` bajó a unos 410 MiB.

## Para Operación

### Integración continua

El pipeline de la Fase 2 no construye todavía estas dos imágenes. Contextos de construcción: `fase3/cliente-web` y `fase3/detector`. Cada `Dockerfile` corre sus propias pruebas; no hace falta otra etapa.

### Métricas del detector

El servicio vigilado va en la etiqueta `objetivo`. En `servicio`, el ServiceMonitor pone `detector`.

| Métrica | Etiquetas | Significado |
|---|---|---|
| `ticketera_anomalia_puntaje` | `objetivo` | Puntaje del Random Cut Forest. `NaN` cuando no se puede evaluar: `NaN > umbral` es falso, así que no alerta |
| `ticketera_anomalia_umbral` | `objetivo` | Umbral en uso. Es una métrica para que la alerta no repita el número |
| `ticketera_anomalia_contribucion` | `objetivo`, `senal` (`latencia`, `errores`, `trafico`) | Qué señal explica el puntaje |
| `ticketera_anomalia_lecturas_total` | `objetivo`, `resultado` (`evaluada`, `calentando`, `sin_trafico`, `sin_datos`, `error`) | Lecturas hechas |
| `ticketera_anomalia_ultima_consulta_segundos` | | Hora Unix de la última consulta correcta a Prometheus |
| `ticketera_anomalia_modelo` | `version`, `origen`, `arboles`, `muestra`, `ventana` | Modelo en uso; vale 1 |

Alertas propuestas:

```yaml
- alert: AnomaliaDetectada
  expr: ticketera_anomalia_puntaje > on (objetivo) ticketera_anomalia_umbral
  for: 30s
- alert: DetectorSinDatos      # sin esto, un detector detenido parece «todo normal»
  expr: time() - ticketera_anomalia_ultima_consulta_segundos > 60 or absent(ticketera_anomalia_ultima_consulta_segundos)
  for: 1m
```

Cómo se obtuvo el umbral, y con qué datos, está en el [ADR-022](adr/ADR-022-umbral-del-detector.md).

### Métrica de la entrada

`ticketera_boletos_validados_total{resultado}`, en el monolito, con `aceptado`, `repetido`, `ya_usado`, `otro_evento` y `no_reconocido`. Un aumento de `no_reconocido` puede ser alguien probando códigos. No lleva el id del boleto ni el del evento.

### Seguir una compra

- **Registros:** `correlationId`. El cliente crea uno por compra y va en la reserva, la orden y los eventos de Kafka.
- **Trazas:** el cliente manda `traceparent` con el mismo id de traza en toda la compra. Pagos ya lo continúa por gRPC y Kafka y escribe `trace_id` en sus registros; falta darle el Collector en `OTEL_EXPORTER_OTLP_ENDPOINT` (`charts/pagos`).
- **Falta para tener una sola traza de punta a punta:** el monolito e Inventario no propagan `traceparent`. En la Práctica 6, Órdenes e Inventario sí lo hacían, y ese trabajo se puede reutilizar. Hay que acordar quién lo lleva al monolito, donde además debe pasar por sus Outbox, como en Pagos.

### Inyectar una falla

```bash
helm -n aplicacion upgrade pagos fase2/charts/pagos --reuse-values --set entorno.PAGOS_LATENCIA=400ms --wait
helm -n aplicacion upgrade pagos fase2/charts/pagos --reuse-values --set-string entorno.PAGOS_FALLAS_PORCENTAJE=20 --wait
helm -n aplicacion rollback pagos --wait
```

Hace falta tráfico constante mientras dura: con menos de 0,5 llamadas por segundo el detector no puntúa.

## Orden de despliegue y vuelta atrás

1. `monolito`, `inventario` y `pagos`. Las migraciones solo agregan: columnas que aceptan nulos en Notificaciones y una tabla en Pagos.
2. `fachada`.
3. `cliente-web` y `borde.yml`.
4. `detector`, cuando Prometheus ya recoge las métricas de los servicios.

Para volver atrás, `helm rollback <release> 0 --wait` en el orden contrario. Las versiones anteriores funcionan con la base ya migrada: no usan las columnas ni la tabla nuevas. Para no usar el modelo de MLflow, se quita el alias `produccion` y se reinicia el detector.
