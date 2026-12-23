# ADR-017: Topología en GCP y alta disponibilidad de los datos

- **Estado:** propuesto por Plataforma (T09, T13, T16). Falta la topología confirmada por el equipo (E5), la respuesta del tutor sobre qué alta disponibilidad espera (E6) y la prueba en GCP (T15). Hasta esa prueba no se afirma alta disponibilidad.
- **Fecha:** 2026-12-23
- **Relacionado:** ADR-010 (topología de la Fase 2), ADR-016 (borde), [`plataforma-gcp.md`](../plataforma-gcp.md) §3, [`dependencias/README.md`](../../infra/dependencias/README.md), [`plataforma-iac.md`](../plataforma-iac.md).

## Contexto

En la calificación se apaga una VM y el sistema tiene que seguir vendiendo. El enunciado pide no declarar alta disponibilidad solo por tener réplicas o volúmenes persistentes, y deja la alta disponibilidad del plano de control como extra.

Restricciones heredadas y nuevas:

- **8 vCPU encendidas a la vez** en la prueba gratuita, sin aumento de cuota.
- **ADR-010:** en la Fase 2 los datos vivían en el nodo de control y el worker que quedaba no tenía CPU para todo. El mismo ADR deja escrito que un tercer worker lo resuelve.
- **Almacenamiento local (local-path):** un volumen queda atado a su VM. Un pod con volumen no arranca en otro nodo, así que la disponibilidad de los datos tiene que venir de tener copias en VMs distintas.
- La Fase 3 agrega observabilidad, MLflow, el detector, el cliente web y el borde: escasea la memoria.

## Alternativas

**Nodos** (las tres caben en 8 vCPU)

| | A. Igual que la Fase 2 | **B. 1 control + 3 workers `e2-highmem-2`** | C. 1 control + 3 workers `e2-standard-2` |
|---|---|---|---|
| Memoria total | 32 GB | **56 GB** | 32 GB |
| Se apaga un worker | Queda uno, sin CPU para lo desalojado | **Quedan dos** | Quedan dos |
| Datos en el control | Sí | **No** | No |
| Cómputo encendido | 0.27 USD/h | **0.34 USD/h** | 0.27 USD/h |

**Datos**

| | **Copias en workers distintos, cada una con su disco local** | Disco de red de GCP que se vuelve a montar en otro nodo | Una copia y respaldos |
|---|---|---|---|
| Se apaga la VM del primario | El operador promueve la réplica: alrededor de un minuto sin escrituras (estimado) | El disco tarda minutos en soltarse de la VM caída, y después arranca el pod | Sin servicio hasta restaurar |
| Lo que agrega | Un operador (CloudNativePG) | El driver CSI de GCE con su cuenta de servicio | Un bucket y su proceso |
| Costo extra | Ninguno | Los discos | El bucket |

## Decisión

**Topología B, en una sola zona (`us-central1-a`), con IP internas fijas (10.10.0.10 a 10.10.0.13), y copias de los datos en workers distintos.**

- **Control (`t23-cp`, `e2-standard-2`)** con su *taint*: no lleva aplicaciones ni datos. Sin réplica: la alta disponibilidad del plano de control es extra y no cabe en 8 vCPU.
- **Tres workers (`e2-highmem-2`, 16 GB cada uno)**, que llevan aplicaciones, datos, observabilidad, Jenkins y el borde.
- **PostgreSQL con CloudNativePG:** primario y réplica síncrona en workers distintos (`ANY 1`, `dataDurability: preferred`), con failover automático y dos copias del operador.
- **Kafka:** tres brokers, uno por worker, con replicación 3 y mínimo 2 en sincronía.
- **Schema Registry y Keycloak:** dos réplicas, preferentemente en workers distintos.
- **Redis y MLflow:** una copia. Ninguno está en la ruta de compra (ADR-005 para Redis; el detector no depende de MLflow para atender).

## Consecuencias

| Falla | Qué se espera | Probado |
|---|---|---|
| Se apaga un worker | La venta sigue. Si ahí estaba el primario de PostgreSQL, alrededor de un minuto sin escrituras mientras se promueve la réplica. Redis o MLflow faltan hasta que vuelve la VM | No: T15 |
| Se apaga el control | Lo que corre sigue atendiendo. No hay `kubectl`, ni reprogramación de pods, ni failover de PostgreSQL hasta que vuelve | No: T15 |
| Se pierden las dos VMs con PostgreSQL | Se pierden los datos: no hay respaldo fuera del clúster (necesita un bucket y la aprobación del equipo) | — |
| Cae la zona | El clúster entero se detiene | — |
| Se pierde el disco de un worker | Se borran el PVC y el pod de esa instancia de PostgreSQL, y el operador la recrea copiando el primario. Kafka necesita el procedimiento de Strimzi para reemplazar un nodo, porque cada broker también es controlador de KRaft | — |

- **Capacidad:** las dependencias piden 2,2 CPU y 8,2 GiB. Con el borde y los servicios de la Fase 2 quedan unas 1,7 CPU de las 5,4 que ofrecen los workers. Escasea la CPU, no la memoria. Si falta, lo primero que se baja son las segundas réplicas de Keycloak y Schema Registry.
- **Costo:** unos 0.41 USD/h encendido y 0.07 USD/h apagado, con discos, IP y balanceador ([`plataforma-gcp.md`](../plataforma-gcp.md) §9).

## Verificación

- **Sin clúster:** `terraform test` rechaza cualquier topología de más de 8 vCPU o con más de un control. Las pruebas de dependencias revisan las dos instancias de PostgreSQL en workers distintos, la réplica síncrona y los brokers solo en workers.
- **Falta en GCP (T15):** apagar la VM del primario y medir el tiempo sin escrituras, apagar el control, y comprobar que Redis y MLflow vuelven con sus datos. Los resultados se agregan aquí.
