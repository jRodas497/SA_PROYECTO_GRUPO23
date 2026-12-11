# Ticketera de conciertos y eventos: documento técnico, Fase 1

Software Avanzado, USAC. Grupo 23. Variante de dominio: **estadio con asientos numerados**.

> **Documento en construcción** (2026-12-10). Las secciones marcadas como *Pendiente* dependen de trabajo que aún no está integrado.

## Índice

1. [Introducción](#1-introducción)
2. [Estado de la implementación](#2-estado-de-la-implementación)
3. [Contexto y contenedores (C4)](#3-contexto-y-contenedores-c4)
4. [Arquitectura hexagonal](#4-arquitectura-hexagonal)
5. [Secuencia de compra y compensación](#5-secuencia-de-compra-y-compensación)
6. [Eventos de dominio](#6-eventos-de-dominio)
7. [Observabilidad](#7-observabilidad)
8. [Decisiones de arquitectura (ADR)](#8-decisiones-de-arquitectura-adr)
9. [Pruebas y evidencia](#9-pruebas-y-evidencia)
10. [Troubleshooting](#10-troubleshooting)
11. [Conclusiones](#11-conclusiones)

## 1. Introducción

Una ticketera tiene que resolver que muchas personas pidan el mismo asiento en el mismo instante, que los pagos fallen y que un lugar nunca se venda dos veces. La Fase 1 la construye como un **monolito modular** en Java 21 con Spring Boot: un solo despliegue con cinco módulos (Catálogo, Inventario, Órdenes, Pagos y Notificaciones) separados con arquitectura hexagonal, que se comunican por puertos y por eventos de dominio publicados con el patrón Outbox.

## 2. Estado de la implementación

| Parte | Estado |
|---|---|
| Esqueleto, contratos `.proto`, infraestructura en Compose | En `develop` |
| Seguridad con Keycloak (JWT y roles) | En `develop` |
| Catálogo | En `develop` |
| Notificaciones, esquemas Avro, idempotencia, correlación, salud | Implementado (Operación), pendiente de PR |
| Inventario (dominio, casos de uso, persistencia) | Rama `feature/inventario-nucleo`, sin integrar; falta su servicio gRPC |
| Órdenes y Pagos | Pendiente |
| Publicador (relay) de la Outbox a Kafka | Pendiente |
| Monolito como contenedor en Compose (Dockerfile) | Pendiente |

## 3. Contexto y contenedores (C4)

Fuente editable de todos los diagramas: [diagramas-arquitectura-ticketera.drawio](diagramas/diagramas-arquitectura-ticketera.drawio).

### Nivel 1: contexto

![Diagrama C4 de contexto](diagramas/C4-Contexto.png)

### Nivel 2: contenedores

![Diagrama C4 de contenedores](diagramas/C4-Contenedores.png)

Las líneas punteadas son conexiones pendientes.

### Componentes del monolito

![Diagrama C4 de componentes del monolito](diagramas/C4-Componentes.png)

## 4. Arquitectura hexagonal

Cada módulo tiene `dominio` (Java puro), `aplicacion` (casos de uso y puertos) y `adaptador` (infraestructura). Las pruebas de ArchUnit fallan si el dominio importa un framework, si la aplicación depende de un adaptador o si un módulo usa el adaptador de otro. Cada módulo tiene su esquema en PostgreSQL.

Ejemplo, el módulo Notificaciones:

![Arquitectura hexagonal del módulo Notificaciones](diagramas/Hexagonal-Notificaciones.png)

## 5. Secuencia de compra y compensación

*Propuesta de integración: Órdenes y Pagos todavía no están implementados.*

![Secuencia de compra y compensación](diagramas/Secuencia-compra.png)

## 6. Eventos de dominio

Seis eventos en Avro, registrados en Schema Registry al levantar Compose. Productores, consumidores, campos y convenciones en el [catálogo de eventos](catalogo-eventos.md).

Cada evento se guarda en la Outbox del módulo en la misma transacción que el cambio de estado. Los consumidores deduplican con Redis y además aplican efectos idempotentes en PostgreSQL ([ADR-005](adr/ADR-005-idempotencia-de-consumidores.md)).

## 7. Observabilidad

- **Registros JSON**, una línea por evento. Cada llamada gRPC registra `modulo`, `operacion`, `resultado`, `duracionMs` y `correlationId`. No se registran metadata, cuerpos, tokens ni códigos QR.
- **Correlación:** el `x-correlation-id` llega en la metadata gRPC (o se genera), se devuelve en la respuesta, se guarda en la Outbox y viaja como header de Kafka. Solo se aceptan hasta 64 caracteres `A-Z a-z 0-9 _ : -`; cualquier otro valor se reemplaza.
- **Salud gRPC:** `liveness` (el proceso responde) y `readiness` (además PostgreSQL). Kafka, Redis y Keycloak quedan fuera a propósito.

Ejemplo real:

```json
{"@timestamp":"2026-12-10T19:12:15.55307177Z","@version":"1","message":"Llamada gRPC terminada","logger_name":"ticketera.plataforma.observabilidad.InterceptorDeCorrelacion","thread_name":"grpc-default-executor-54","level":"INFO","level_value":20000,"correlationId":"rafaga-20261210T191152Z-131","modulo":"inventario","operacion":"ticketera.v1.InventarioService/ReservarAsiento","resultado":"OK","duracionMs":2010}
```

## 8. Decisiones de arquitectura (ADR)

| ADR | Tema | Responsable | Estado |
|---|---|---|---|
| 001 | Estilo de arquitectura (monolito modular hexagonal) | Plataforma | *Pendiente de redactar* |
| 002 | Estrategia contra la sobreventa | Aplicación | Borrador en la rama `feature/inventario-nucleo` (`docs/adr/`): actualización condicional atómica más restricciones únicas |
| 003 | Tipo de Saga | Aplicación | *Pendiente de redactar* |
| [004](adr/ADR-004-extraccion-fase2.md) | Módulos a extraer en la Fase 2 | Conjunta | Propuesto |
| [005](adr/ADR-005-idempotencia-de-consumidores.md) | Idempotencia de los consumidores | Operación | Propuesto |

## 9. Pruebas y evidencia

| Prueba | Cómo se ejecuta | Resultado al 2026-12-10 |
|---|---|---|
| Automáticas | `./mvnw verify` | 144 pasan ([salida](evidencias/pruebas-automaticas.txt)) |
| Eventos duplicados (Kafka, Redis, PostgreSQL reales) | `EventosDuplicadosTest` | Un solo boleto con duplicados, Redis vacío, Redis caído y 20 hilos |
| 200 solicitudes por un asiento | `pruebas/concurrencia/ejecutar.sh` | Solo [ensayo](evidencias/ensayo-concurrencia/LEEME.md): 1 éxito, 199 rechazos. **Falta la corrida oficial** |
| Compra de la reserva ganadora: una venta y un boleto | `pruebas/concurrencia/completar_compra.py <carpeta>` | **Sin ejecutar:** necesita Órdenes y Pagos |
| Flujo de compra con grpcurl | `pruebas/flujo/flujo_compra.py` | En `develop` más Operación: 5 casos pasan, 5 bloqueados, 2 omitidos. **Falta compra, rechazo, expiración, pago tardío y cobro o boleto duplicado** |

## 10. Troubleshooting

Detección, diagnóstico, recuperación y verificación de cada falla en la [guía de troubleshooting](troubleshooting.md).

## 11. Conclusiones

- Separar un esquema por módulo y comunicarlos solo por puertos permitió que cada bloque avanzara por separado: el núcleo de Inventario compiló dentro del monolito sin cambios en el ensayo de integración.
- La protección contra duplicados y sobreventa tiene que vivir en PostgreSQL. Redis acelera el caso normal, pero las pruebas con Redis vacío y caído muestran que la corrección no depende de él.
- Definir qué cuenta para la salud evita reinicios inútiles: con Kafka o Redis detenidos las consultas siguen funcionando.
- *Pendiente:* conclusiones sobre la Saga y el flujo completo, cuando Órdenes y Pagos estén integrados.
