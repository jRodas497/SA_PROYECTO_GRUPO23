# ADR-010: Topología del clúster y ubicación de los servicios con estado

- **Estado:** aceptado (revisado por el equipo el 2026-12-19). Propuesto por Plataforma (T18–T20) el 2026-12-15. La sección "Verificación" tiene los resultados del clúster de GCP.
- **Fecha:** 2026-12-15
- **Relacionado:** [`acuerdos-infra.md`](../acuerdos-infra.md) §1 y §6, INC-03 e INC-04 del plan de coordinación.

## Contexto

El enunciado pide un nodo de control y al menos dos workers, que el sistema siga vendiendo al drenar un worker, PostgreSQL y Redis como StatefulSets con volúmenes persistentes y Kafka con un factor de replicación justificado. Hay que conciliar eso con dos restricciones:

1. **Almacenamiento local.** En VMs creadas a mano no hay almacenamiento de red sin instalar algo más. Con `local-path`, un PVC queda atado al nodo donde se creó: un pod con estado **no se mueve** si se drena su nodo. Tener réplicas o PVC no es lo mismo que tener failover de datos.
2. **Capacidad.** La prueba gratuita de GCP permite 8 vCPU a la vez. Con un control y dos workers no sobra CPU para que un worker absorba todo lo del otro.

## Alternativas

| | Datos en un worker | **Datos en el nodo de control** | Almacenamiento de red (NFS o disco de GCP) | PostgreSQL con réplica y failover (operador) |
|---|---|---|---|---|
| Drenar un worker | Si es ese worker, la venta se detiene | **Sigue vendiendo** | Se mueve, con corte de 30–90 s | Failover en segundos |
| Complejidad | Baja | **Baja** | Media: servidor NFS o driver CSI, permisos de GCP | Alta: operador nuevo, ADR aparte |
| Punto único de falla | Ese worker | **El nodo de control** (que ya lo es para el plano de control) | El servidor NFS | Ninguno en datos |
| Encaja en 28 h | Sí | **Sí** | Justo | No |

## Decisión

1. **Capa de datos en un nodo etiquetado `ticketera.io/datos=si`**, que por defecto es el nodo de control (con tolerancia a su *taint*). Allí corren PostgreSQL, Redis, Prometheus y el operador Strimzi. Las aplicaciones no tienen la tolerancia, así que nunca compiten con el plano de control.
2. **PostgreSQL:** una instancia con **una base y un rol exclusivos por dueño** (`ticketera`/`monolito`, `inventario`, `pagos`, `keycloak`), `CONNECT` revocado a `PUBLIC` y roles sin privilegios especiales. Es la propuesta de INC-04; si el tutor exige instancias separadas se crea un StatefulSet por servicio con los mismos nombres de Secret, sin tocar los charts.
3. **Kafka:** tres nodos KRaft con rol doble, **uno por nodo del clúster** (antiafinidad obligatoria y tolerancia al nodo de control). Factor de replicación **3**, `min.insync.replicas = 2`, productores con `acks=all`, `unclean.leader.election.enable = false`.
4. **Aplicaciones** (incluidos Keycloak y Schema Registry): dos réplicas o más en los workers, antiafinidad **preferida**, PDB `minAvailable: 1`.

### Por qué replicación 3 con mínimo 2

| Brokers vivos | Quorum KRaft (3 votantes) | Escrituras con `acks=all` | Durabilidad de lo confirmado |
|---|---|---|---|
| 3 | Sí | Sí | 2 o 3 copias |
| 2 (un worker drenado) | Sí (2 de 3) | **Sí** | 2 copias |
| 1 | No | **No:** `NOT_ENOUGH_REPLICAS`; la Outbox retiene los eventos | Lo ya confirmado sigue en al menos un broker |

Con factor 2 y mínimo 1 se seguiría escribiendo con un solo broker, pero un mensaje confirmado podría existir en una sola copia y perderse con ese disco. Con factor 3 y mínimo 3, un drain detendría todas las escrituras. **3/2 es el único valor que sobrevive al drain sin aceptar mensajes con una sola copia.**

## Consecuencias

- **Positivas:** drenar cualquiera de los dos workers no toca PostgreSQL ni Redis; Kafka mantiene quorum e ISR; Prometheus sigue registrando durante la prueba de drain.
- **Negativas y límites (no se afirma HA de datos):**
  - Si el nodo de control se cae o se drena, PostgreSQL y Redis se detienen y la venta para hasta que vuelva. El plano de control ya es punto único de falla (su HA es un extra que no se implementa).
  - El broker del worker drenado queda `Pending` hasta el `uncordon` (su volumen es local); el clúster funciona con dos.
  - Durante un drain, el worker que queda no tiene CPU para todas las réplicas desalojadas: cada servicio sigue con una réplica lista y algunas quedan `Pending`; el HPA no puede crecer hasta el `uncordon` (acuerdos-infra §1.1).
  - Respaldo: `pg_dump` por base antes de cada corte de datos (T03, T11); no hay respaldo continuo.
- **Revisar si:** la cuota permite un tercer worker (resuelve la capacidad del drain sin cambiar manifiestos), el tutor exige instancias PostgreSQL separadas (INC-04) o exige que también se pueda drenar el nodo de control.

## Verificación

| Qué | Cómo | Resultado |
|---|---|---|
| Aislamiento entre bases, corte y rollback de permisos | `pruebas/plataforma/probar_bases.sh` (PostgreSQL 18.7 real en Docker, migraciones reales de la Fase 1) | Pasa, ver `docs/evidencias/plataforma/bases-*.txt` |
| Manifiestos válidos contra Kubernetes 1.36 y los CRD de Strimzi 1.4.0 | `pruebas/plataforma/validar_manifiestos.sh` | Pasa, ver `docs/evidencias/plataforma/manifiestos-*.txt` |
| Brokers en nodos distintos, ISR, quorum | `infra/verificar-plataforma.sh` en el clúster | Pasa en GCP el 2026-12-18, ver [`plataforma-20261218T035735Z.txt`](../evidencias/plataforma/plataforma-20261218T035735Z.txt) |
| Venta durante el drain de un worker | `pruebas/drain/drenar_worker.sh` con la carga de T13 y la auditoría de T07 | Pasa en GCP el 2026-12-19 al tercer intento: una réplica lista por servicio, Kafka con `min.insync.replicas` y cero sobreventa. Con un solo worker, la mayoría de las reservas no llegó a boleto ([documento técnico, sección 14](../README.md#drain-de-un-worker)) |
