# Diagramas de la Fase 2

Fuentes editables en draw.io (`.drawio`) y su exportación en PNG, igual que los diagramas de la Fase 1 en [../](../). Se abren con draw.io de escritorio, con la extensión de VS Code o en app.diagrams.net.

Para regenerar el PNG después de editar una fuente, desde draw.io: Archivo, Exportar como, PNG, con zoom al 100 % y fondo blanco. También se puede desde la terminal:

```bash
docker run --rm -e HOME=/tmp -v "$PWD":/data rlespinasse/drawio-desktop-headless \
  -x -f png -o /data/<diagrama>.png /data/<diagrama>.drawio
```

| Diagrama | Fuente | Imagen | Dueño |
|---|---|---|---|
| Contenedores (C4 nivel 2) después de la extracción | [c4-contenedores.drawio](c4-contenedores.drawio) | [c4-contenedores.png](c4-contenedores.png) | Plataforma (T24) |
| Despliegue en Kubernetes: nodos, namespaces y réplicas | [despliegue-kubernetes.drawio](despliegue-kubernetes.drawio) | [despliegue-kubernetes.png](despliegue-kubernetes.png) | Plataforma (T24) |
| Strangler Fig antes y después de la extracción | [strangler-fig.drawio](strangler-fig.drawio) | [strangler-fig.png](strangler-fig.png) | Aplicación |
| Secuencia de la Saga con pago fallido y timeout | [secuencia-saga-fallos.drawio](secuencia-saga-fallos.drawio) | [secuencia-saga-fallos.png](secuencia-saga-fallos.png) | Aplicación |
| Pipeline de Jenkins | [pipeline-jenkins.drawio](pipeline-jenkins.drawio) | [pipeline-jenkins.png](pipeline-jenkins.png) | Operación (T16) |

## Contenedores (C4 nivel 2)

Muestra el sistema después de extraer Inventario (Java 21, Spring Boot) y Pagos (Go, según [docs/contratos/pagos.md](../../contratos/pagos.md)).

- **Fachada:** la fachada Envoy recibe todo el gRPC externo y lo enruta por método.
- **Pagos:** solo el monolito llama a Pagos.
- **Datos:** cada servicio tiene su base y publica sus eventos por Outbox en Kafka, con esquemas Avro validados en Schema Registry.
- **Líneas punteadas:** dependencias de control, es decir JWKS, esquemas y raspado de métricas.

![C4 nivel 2 de la Fase 2](c4-contenedores.png)

## Despliegue en Kubernetes

Muestra un nodo de control y dos workers con sus namespaces y las réplicas mínimas.

- **Nodo de control (`ticketera.io/datos=si`):** aloja la capa de datos, el broker `doble-0` de Kafka y Prometheus.
- **Workers:** cada uno tiene una réplica de cada servicio, un broker de Kafka, la fachada, Keycloak y Schema Registry.
- **Más detalle:** los puertos, los nombres DNS y la capacidad por nodo están en [docs/acuerdos-infra.md](../../acuerdos-infra.md).

![Despliegue en Kubernetes de la Fase 2](despliegue-kubernetes.png)

## Strangler Fig

Compara el sistema antes y después de sacar Inventario y Pagos del monolito.

- **Antes:** todas las rutas de la fachada van al monolito y una sola base, `ticketera`, tiene los cinco esquemas. Las bases `inventario` y `pagos` ya existen, pero sin datos.
- **Después:** la fachada manda `ObtenerDisponibilidad` y `ReservarAsiento` a Inventario y el resto al monolito. Pagos no tiene ruta: solo lo llama el monolito. Cada servicio usa su base y publica su propia outbox en Kafka.
- **Corte:** la nota de abajo resume el orden del corte y la vuelta atrás. El detalle está en [infra/datos/postgres/corte](../../../infra/datos/postgres/corte/README.md).

![Strangler Fig antes y después de la extracción](strangler-fig.png)

## Secuencia de la Saga con fallos

Primero se muestra lo común (reservar el asiento y crear la orden) y después dos escenarios, con los estados de la orden en azul.

- **Pago rechazado:** la orden pasa de `PENDIENTE_PAGO` a `RECHAZADA` y la Saga libera la reserva en Inventario.
- **Timeout al cobrar:** un plazo vencido no se toma como rechazo, porque la Saga consulta el pago antes de decidir. Si el cobro no existe se reintenta; si ya existe se sigue como pago aprobado hasta `COMPLETADA`.
- **Fuera del diagrama:** la compensación del dinero (`COMPENSANDO` y `COMPENSADA`), que se explica en el [contrato de la Saga](../../contratos/saga.md).

![Secuencia de la Saga con pago fallido y timeout](secuencia-saga-fallos.png)

## Pipeline de Jenkins

Muestra las etapas del [`Jenkinsfile`](../../../Jenkinsfile) y el pod donde corre cada una ([ADR-013](../../adr/ADR-013-pipeline-de-entrega.md)).

- **Todas las ramas:** pruebas en paralelo y construcción de las imágenes.
- **`develop` y `main`:** además publican las imágenes con el SHA del commit.
- **Solo `develop`:** despliega con Helm, prueba por la fachada y, si algo falla, vuelve a la revisión anterior.

![Pipeline de Jenkins](pipeline-jenkins.png)
