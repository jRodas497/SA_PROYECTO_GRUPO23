# Observabilidad en producción

Este documento junta en un solo lugar qué se observa de la Ticketera en el clúster de GCP, dónde se guarda cada señal y cómo se sigue una compra desde la alerta hasta la línea de código. Los detalles de instalación están en el [README del stack](../infra/observabilidad/README.md). Los objetivos y las alertas están en el [ADR-018](adr/ADR-018-slos-y-alertas.md). Qué hacer con cada alerta está en el [runbook](operacion-runbook.md).

![Flujo de señales](diagramas/flujo-senales.png)

Fuente editable: [`diagramas/flujo-senales.drawio`](diagramas/flujo-senales.drawio).

## Índice

1. [Qué se observa](#1-qué-se-observa)
2. [Cómo se une una compra](#2-cómo-se-une-una-compra)
3. [SLO y alertas](#3-slo-y-alertas)
4. [Dashboards](#4-dashboards)
5. [Investigar una alerta](#5-investigar-una-alerta)
6. [Límites conocidos](#6-límites-conocidos)

## 1. Qué se observa

| Señal | Quién la produce | Dónde se guarda | Cuánto dura | Cómo se consulta |
|---|---|---|---|---|
| Métricas | Cada servicio en `/metrics` o `/actuator/prometheus`, más Kafka, PostgreSQL, Traefik, cert-manager, kube-state-metrics y node-exporter | Prometheus (`monitoreo`) | 3 días | PromQL en Grafana o en `localhost:9090` |
| Logs | Los servicios escriben JSON en la salida estándar y Alloy los lee de cada nodo | Loki | 72 h | LogQL en Grafana, Explore |
| Trazas | Monolito, Inventario y Pagos por OTLP/gRPC al Collector | Jaeger, en memoria | Hasta 20 000 trazas o hasta que Jaeger se reinicia | Jaeger en `localhost:16686` o Grafana |
| Alertas | Las PrometheusRule de [`reglas/`](../infra/observabilidad/reglas/) | Alertmanager | Mientras estén activas | Correo, Alertmanager en `localhost:9093` |

Cada servicio queda con el mismo nombre en las tres señales: `servicio` en las métricas, `app` en Loki y `service.name` en Jaeger. Todos salen de `app.kubernetes.io/name`. Por eso Grafana puede pasar de un panel a los logs del mismo servicio sin traducir nombres.

Los servicios no dependen del stack. Si el Collector, Loki o Prometheus no responden, la venta sigue y solo se pierden las señales de ese rato ([contratos, sección 4](operacion-contratos.md)).

## 2. Cómo se une una compra

Una compra tiene dos identificadores, y los dos van en cada línea de log:

- **`correlationId`.** Viaja en la cabecera `x-correlation-id`. Si el cliente no la manda, el primer servicio genera una. Va en la metadata gRPC y en los eventos de Kafka, y se guarda en las outbox. Sirve para buscar en Loki sin abrir Jaeger.
- **`trace_id`.** Lo crea OpenTelemetry. Viaja como `traceparent` en la metadata gRPC y en los headers de Kafka. Cuando un evento espera en la outbox o un cobro espera a la tarea de la Saga, se guarda en `<esquema>.outbox_trazas` o en `ordenes.trazas_de_orden`, y por eso la traza no se corta.

Una compra completa queda en una sola traza de Jaeger:

```
CrearOrden (monolito)
├── ObtenerReservaVigente (inventario)
├── send orden-creada
└── pedirCobros (tarea de la Saga, retoma la traza de la orden)
    └── CobrarOrden (pagos)
        └── send pago-aprobado
            └── process pago-aprobado (monolito)
                ├── ConfirmarReserva (inventario)
                └── send boleto-emitido
```

`ReservarAsiento` entra en la misma traza solo si el cliente manda el mismo `traceparent` en la reserva y en la orden. Si no, queda como una traza aparte, que se encuentra por su `correlationId`.

Saltos entre señales en Grafana:

| Desde | Hacia | Cómo |
|---|---|---|
| Un panel de métricas | Logs del servicio | Correlación sobre el campo `servicio` |
| Una línea de Loki | Su traza | Campo derivado `trace_id` |
| Un span de Jaeger | Sus logs | Busca el `trace_id` en Loki, 5 minutos antes y después |

Consultas de Loki que más se usan:

```logql
{namespace="aplicacion"} | correlation_id="<id de la compra>"
{namespace="aplicacion"} | trace_id="<trace_id>"
{namespace="aplicacion", app="monolito", level="ERROR"}
```

## 3. SLO y alertas

| SLO | Qué mide | Objetivo | Ventana | Presupuesto |
|---|---|---|---|---|
| Disponibilidad de la compra | Llamadas a `ReservarAsiento`, `CrearOrden`, `ConsultarOrden` y `CobrarOrden` que no terminan con error del servidor | 99 % | 24 h | 1 % de las llamadas |
| Latencia de `ReservarAsiento` | Reservas atendidas por Inventario en menos de 0,5 s | 95 % | 24 h | 5 % de las reservas |

Cada SLO tiene dos alertas de consumo del presupuesto. El **consumo rápido** (12 veces el ritmo permitido, ventanas de 5 y 1 minutos) es crítico. El **consumo lento** (2 veces, ventanas de 30 y 5 minutos) es una advertencia. El cálculo de cada umbral está en el [ADR-018](adr/ADR-018-slos-y-alertas.md).

Las demás alertas son `ServicioCaido`, `KafkaLagAlto`, `AnomaliaDetectada`, `DetectorSinDatos`, `NodoNoListo` y `CertificadoNoListo`. La tabla del [runbook](operacion-runbook.md#índice) dice en cuánto llega cada una.

Las alertas con `equipo="ticketera"` van por correo (SMTP con STARTTLS en el 587). Se agrupan por alerta y servicio, el primer correo sale a los 30 segundos y llega otro al resolverse. La cuenta, la contraseña de aplicación y los destinatarios se leen de `observabilidad.env`, que no está en Git. La contraseña queda en el Secret `alertmanager-correo` ([plantilla](../infra/observabilidad/alertmanager/correo.env.ejemplo)).

## 4. Dashboards

Grafana los carga del ConfigMap `ticketera-dashboards-fase3`. Sus UID son fijos, así los enlaces y los nombres de panel que van en los correos no se rompen.

| UID | Para qué | Paneles principales |
|---|---|---|
| `ticketera-slo` | ¿Se cumplen los SLO? ¿Cuánto presupuesto queda? | SLI de 24 h, presupuesto restante, consumo, llamadas por método, p95 de `ReservarAsiento` |
| `ticketera-red` | Llamadas, errores y duración de un servicio | Por método y por código, pods que responden, CPU, WARN y ERROR de Loki |
| `ticketera-anomalia` | Qué ve el detector | Puntaje contra umbral, señal que más pesa, última consulta, modelo en uso |
| `ticketera-kafka` | ¿La Saga lee al día? | Lag por tópico y partición, particiones sin offset (`-1`), brokers |
| `ticketera-nodos` | Estado de las máquinas y del certificado | Nodos listos, CPU, memoria, disco, pods por nodo, días hasta el vencimiento |

También se cargan los dos dashboards de la Fase 2 (técnico y de negocio), sin cambios.

## 5. Investigar una alerta

1. **El correo** dice qué alerta es, de qué servicio, qué significa y qué sección del runbook mirar.
2. **El dashboard** del enlace muestra desde cuándo pasa y en qué método o pod.
3. **Los logs.** Desde el panel se salta a los logs del servicio con nivel ERROR y se elige una línea de la hora del problema.
4. **La traza.** El `trace_id` de esa línea abre la compra en Jaeger y muestra qué llamada falló primero y cuánto esperó cada una.
5. **El arreglo** está en la sección del runbook. Si la alerta llegó tarde, no llegó o no hacía falta, se escribe un postmortem con la [plantilla](operacion-postmortem.md).

El [ensayo de alertas](../infra/observabilidad/ensayo/README.md) provoca cada falla y mide cuánto tarda su alerta.

## 6. Límites conocidos

- **Prometheus y Alertmanager tienen un solo pod**, con disco `local-path`. Si se apaga el worker donde están, no hay alertas hasta que vuelve. Dos réplicas de Prometheus no caben en los 500m de CPU del stack.
- **Jaeger guarda en memoria.** Al reiniciarse se pierden las trazas anteriores.
- **El SLO de la compra se mide en los servidores.** No cuenta las llamadas que la fachada rechaza antes de llegar a un servicio. Si Pagos cae del todo, el circuito del monolito se abre y deja de llamar a `CobrarOrden`: el SLO cuenta las fallas hasta ese momento y después solo las pruebas del circuito, así que subestima las compras sin cobrar. La caída igual llega por `ServicioCaido`.
- **Los contadores de errores aparecen con el primer error.** Un servicio sin errores todavía no tiene la serie, por eso las reglas usan `or vector(0)`. El primer error de cada código no suma en `rate`, porque no hay un valor anterior con qué compararlo.
- **Sin alerta para el firewall de GCP ni para el redirect de Keycloak.** El clúster no ve el firewall. Un redirect roto solo baja el tráfico. Los dos se detectan como dice el runbook.
