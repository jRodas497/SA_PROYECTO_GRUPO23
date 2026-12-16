# Diagramas de la Fase 2 (Plataforma)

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
| Strangler Fig antes y después | pendiente | | Aplicación (T08) |
| Secuencia de la Saga con pago fallido y timeout | pendiente | | Aplicación (T08) |
| Pipeline de Jenkins | pendiente | | Operación (T16) |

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
