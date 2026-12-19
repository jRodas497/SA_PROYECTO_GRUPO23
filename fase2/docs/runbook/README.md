# Runbook de la Fase 2

Pasos para diagnosticar y corregir las fallas que el enunciado anuncia para la calificación (§7). Cada falla sigue el mismo orden: **síntoma → diagnóstico → corrección → validación**. Los nombres, puertos y Secrets son los de [`docs/acuerdos-infra.md`](../acuerdos-infra.md).

- **Estado:** Plataforma (T24) escribió la parte de infraestructura. Operación completó Pagos (§1) y el pipeline (§6). Las secciones marcadas **[Aplicación]** las completa Integrante 1 (Saga, circuit breaker) con el comportamiento real de su código.
- Ninguna corrección borra datos, tópicos ni PVC. Si un paso pide borrar algo con estado, está mal: parar y revisar.

## 0. Primeros 60 segundos (cualquier falla)

```bash
kubectl get nodes
kubectl get pods -A -o wide | grep -v -E 'Running|Completed'     # lo que no está sano
kubectl get events -A --sort-by=.lastTimestamp | tail -30
kubectl -n aplicacion get deploy,hpa,pdb
kubectl -n plataforma get kafka,kafkatopic,deploy
```

En Grafana (`kubectl -n observabilidad port-forward svc/monitoreo-grafana 3000:80`): el dashboard técnico muestra qué servicio sube su tasa de errores o su p95, cuántas réplicas tiene y el lag de cada grupo de consumidores. Ver primero **qué cambió y cuándo**: la hora del primer error apunta a la causa.

Registros por servicio (JSON, una línea por evento, con `correlationId`):

```bash
kubectl -n aplicacion logs deploy/monolito --since=10m | grep -E '"level":"(ERROR|WARN)"' | tail
kubectl -n aplicacion logs -l app.kubernetes.io/name=pagos --since=10m --prefix | tail -50
kubectl -n plataforma logs deploy/fachada --since=5m | grep -v '"grpcStatus":0' | tail   # llamadas fallidas en la entrada
```

La fachada registra cada llamada con `metodo`, `destino`, `grpcStatus` y `banderas`. Banderas útiles: `UO` rechazo por saturación (backpressure), `UF` no pudo conectar al backend, `UH` el destino no tiene pods sanos, `UT` venció el plazo de la ruta, `NR` método sin ruta.

## 1. Pods de Pagos eliminados en plena venta

**Síntoma.** `kubectl delete pod` de una o ambas réplicas de Pagos. En Grafana sube `UNAVAILABLE` de `PagosService` y las órdenes se acumulan en `PENDIENTE_PAGO`.

**Diagnóstico.**

```bash
kubectl -n aplicacion get pods -l app.kubernetes.io/name=pagos -o wide -w      # los reemplaza el ReplicaSet
kubectl -n aplicacion describe pod -l app.kubernetes.io/name=pagos | grep -A5 -E 'Events|Readiness'
kubectl -n aplicacion get endpointslices -l kubernetes.io/service-name=pagos-pods
```

**Qué debe pasar sin intervenir.** El Deployment crea pods nuevos de inmediato; quedan fuera del Service hasta pasar la readiness (`ticketera.v1.PagosService`, exige su base). Mientras tanto **[Aplicación]** el circuit breaker del monolito se abre y la tarea de cobros reintenta con el mismo `orden_id`: no hay cobro doble porque `UNIQUE (orden_id)` está en la base de Pagos (contrato de Pagos §5).

**Corrección.** Normalmente ninguna. Si los pods nuevos no pasan a `Ready`: ver la falla 3 (Secret) o la 4 (probe).

**Validación.** `kubectl -n aplicacion get deploy pagos` con 2/2; en Grafana la tasa de `CobrarOrden` exitosas vuelve y las órdenes `PENDIENTE_PAGO` bajan. Órdenes con más de un pago, tiene que dar 0:

```bash
kubectl -n datos exec -i postgres-0 -- sh -c 'psql -U "$POSTGRES_USER" -d pagos -At' <<'SQL'
SELECT count(*) FROM (SELECT orden_id FROM pagos.pagos GROUP BY orden_id HAVING count(*) > 1) AS repetidas;
SQL
```

## 2. Nodo drenado

**Síntoma.** `kubectl drain <worker>`. Pods en `Terminating` y luego en otro nodo o en `Pending`.

**Diagnóstico.**

```bash
kubectl get nodes                                    # el nodo aparece SchedulingDisabled
kubectl get pods -A -o wide --field-selector spec.nodeName=<worker>
kubectl get pods -A --field-selector status.phase=Pending
kubectl describe pod <pod-pending> | sed -n '/Events/,$p'   # Insufficient cpu / volume node affinity conflict
kubectl get pdb -A                                    # ALLOWED DISRUPTIONS = 0 frena el drain hasta que haya réplica lista
```

**Qué debe pasar.** El PDB (`minAvailable: 1`) deja desalojar una réplica a la vez; la otra sigue atendiendo. Las réplicas desalojadas van al worker que queda si hay CPU; si no, quedan `Pending` (límite de capacidad conocido, acuerdos-infra §1.1). El broker de Kafka de ese nodo queda `Pending` porque su volumen es local; los otros dos mantienen el ISR (`min.insync.replicas = 2`) y se sigue publicando. PostgreSQL y Redis están en el nodo de control y no se mueven.

**Corrección.** Cuando termine la prueba: `kubectl uncordon <worker>`. Los pods `Pending` se programan solos. Si un drain se queda esperando un PDB más de 2 minutos, ver qué pod no está listo (`kubectl get pods -A | grep -v Running`) en vez de forzar con `--disable-eviction`.

**Después del `uncordon`, repartir de nuevo.** Kubernetes no regresa los pods al nodo que vuelve, y la antiafinidad de los charts es preferida: solo cuenta al crear un pod. Si no se reparten, el siguiente drain puede llevarse las dos réplicas de un servicio a la vez, que fue lo que pasó en el intento 2 de la prueba de drain del 2026-12-19. Un `rollout restart` no basta, porque durante el reemplazo las réplicas viejas desvían a las nuevas hacia el otro nodo y pueden terminar juntas. Lo que funciona es borrar una réplica de cada par que quedó junto, de una en una:

```bash
kubectl get pods -A -o custom-columns=POD:.metadata.name,NODO:.spec.nodeName --no-headers \
  | grep -E "^(fachada|keycloak|schema-registry|monolito|inventario|pagos)-" | sed 's/\.us-central1.*//' | sort
kubectl -n <ns> delete pod <una-de-las-dos-réplicas-del-mismo-nodo>
kubectl -n <ns> rollout status deploy/<servicio>
```

El reemplazo prefiere el nodo donde no está la otra réplica. Si queda otra vez en el mismo nodo o en `Pending`, ese nodo no tiene CPU libre para reservar: revisar `kubectl describe node <worker> | grep -A5 "Allocated resources"`.

**Validación.** `kubectl -n plataforma get kafka ticketera` en `Ready`; sin particiones subreplicadas:

```bash
kubectl -n plataforma exec ticketera-doble-0 -c kafka -- bin/kafka-topics.sh --bootstrap-server localhost:9092 \
  --describe --under-replicated-partitions
```

Prueba repetible con evidencia: `pruebas/drain/drenar_worker.sh <worker>` (ver §8). Con la venta flash como carga, `ESPERA_DRAIN=60` hace que el drain empiece cerca de la apertura y no antes de la primera compra.

## 3. Secret roto

**Síntoma.** Alguien cambia o borra una clave de un Secret (por ejemplo `pagos-bd`). Los pods que ya corrían siguen bien; los nuevos fallan. Puede pasar desapercibido hasta el próximo reinicio o despliegue.

**Diagnóstico.**

```bash
kubectl -n aplicacion get pods | grep -E 'CreateContainerConfigError|CrashLoopBackOff|0/1'
kubectl -n aplicacion describe pod <pod> | grep -E 'secret|Secret|key'   # "couldn't find key contrasena in Secret"
kubectl -n aplicacion get secret pagos-bd -o jsonpath='{.data}' | python3 -c 'import json,sys; print(sorted(json.load(sys.stdin)))'
kubectl -n aplicacion logs <pod> --previous | tail -20                   # contraseña incorrecta: "password authentication failed"
```

- `CreateContainerConfigError`: falta el Secret o la clave (nombres y claves en acuerdos-infra §7).
- El pod arranca pero no queda listo y el registro dice `password authentication failed`: la clave existe con un valor distinto del rol en PostgreSQL.

**Corrección.** El valor correcto está en `datos/postgres-roles`, que es la fuente para crear los roles:

```bash
infra/secretos/crear-secretos.sh            # recrea los Secrets que falten, con los valores vigentes
# Si el Secret existe pero con un valor equivocado, recrear solo ese:
kubectl -n aplicacion delete secret pagos-bd && infra/secretos/crear-secretos.sh
kubectl -n aplicacion rollout restart deployment/pagos
```

Nunca se pega una contraseña en la línea de comandos ni en el chat.

**Validación.** `kubectl -n aplicacion rollout status deployment/pagos` y readiness en verde.

## 4. Probe roto

**Síntoma.** Un despliegue cambia una sonda (puerto, nombre de servicio de salud o un `periodSeconds`/`failureThreshold` demasiado corto). Pods en `CrashLoopBackOff` con reinicios crecientes, o en `Running` pero `0/1` sin tráfico.

**Diagnóstico.**

```bash
kubectl -n aplicacion get pods -l app.kubernetes.io/name=<svc>          # RESTARTS crece: liveness; 0/1 fijo: readiness
kubectl -n aplicacion describe pod <pod> | grep -E 'Liveness|Readiness|Startup|Unhealthy|Killing'
kubectl -n aplicacion get deploy <svc> -o jsonpath='{range .spec.template.spec.containers[0]}{.startupProbe}{"\n"}{.livenessProbe}{"\n"}{.readinessProbe}{"\n"}{end}'
# Probar la sonda a mano: la imagen del monolito trae grpc_health_probe (monolito/Dockerfile)
kubectl -n aplicacion get pod <pod> -o jsonpath='{.status.podIP}'
kubectl -n aplicacion exec deploy/monolito -- /bin/grpc_health_probe -addr=<ip-del-pod>:9090 -service=readiness
```

Valores correctos (acuerdos-infra §5 y §9): puerto 9090; Monolito e Inventario `liveness`/`readiness`; Pagos `""`/`ticketera.v1.PagosService`; startup de 180 s para Java y 60 s para Go.

**Corrección.** Si vino de un despliegue de Helm: `helm rollback <release> 0 -n aplicacion --wait` (falla 6). Si alguien editó el Deployment a mano: `helm upgrade --install <release> charts/<release> -n aplicacion --reuse-values` restaura la sonda del chart.

**Validación.** Pods `1/1` y `RESTARTS` estable durante 2 minutos.

## 5. Broker de Kafka detenido

**Síntoma.** Se borra o se detiene un pod `ticketera-doble-N`. Avisos de reconexión en los productores; picos de lag.

**Diagnóstico.**

```bash
kubectl -n plataforma get pods -l strimzi.io/cluster=ticketera -o wide
kubectl -n plataforma get kafka ticketera -o jsonpath='{.status.conditions}'
B=$(kubectl -n plataforma get pods -l strimzi.io/pool-name=doble --field-selector status.phase=Running -o jsonpath='{.items[0].metadata.name}')
kubectl -n plataforma exec $B -c kafka -- bin/kafka-topics.sh --bootstrap-server localhost:9092 --describe --under-min-isr-partitions
kubectl -n plataforma exec $B -c kafka -- bin/kafka-metadata-quorum.sh --bootstrap-server localhost:9092 describe --status
```

En Grafana: `kafka_consumergroup_lag` por grupo y tópico; `ticketera_outbox_pendientes` sube si no se puede publicar. Un `-1` en una partición no es una falla: el grupo todavía no confirmó ningún offset ahí. El panel del dashboard técnico lo lleva a 0 con `clamp_min`.

Sin Grafana, el mismo dato por el proxy del API server (la imagen de Prometheus no trae `wget` ni `curl`):

```bash
kubectl get --raw "/api/v1/namespaces/observabilidad/services/monitoreo-kube-prometheus-prometheus:9090/proxy/api/v1/query?query=sum%20by%20(consumergroup,topic)%20(clamp_min(kafka_consumergroup_lag,0))"; echo
```

**Qué debe pasar.** Con un broker caído quedan dos réplicas en ISR y dos votantes de KRaft de tres: se sigue produciendo y consumiendo; los líderes se reasignan solos. Strimzi recrea el pod; vuelve al mismo nodo (su volumen es local) y se pone al día.

Con **dos** brokers caídos, las particiones quedan por debajo de `min.insync.replicas` y los productores reciben `NOT_ENOUGH_REPLICAS`: **es correcto**, no se aceptan mensajes con una sola copia. La Outbox de cada servicio retiene los eventos y los publica al volver (sin pérdida silenciosa).

**Corrección.** Ver por qué no vuelve el pod (`kubectl -n plataforma describe pod ticketera-doble-N`): nodo cordonado, PVC en otro nodo, falta de memoria. No borrar el PVC ni el KafkaTopic para "destrabar". Logs del operador: `kubectl -n plataforma logs deploy/strimzi-cluster-operator --since=10m | tail`.

**Validación.** `kubectl -n plataforma get kafka ticketera` en `Ready`, `--under-replicated-partitions` vacío, lag de vuelta a cero y `ticketera_outbox_pendientes` en cero.

## 6. Versión defectuosa desplegada con Helm

**Síntoma.** Después de `helm upgrade`, los pods nuevos no quedan listos (imagen inexistente, sonda rota, configuración mala) o empiezan a responder errores.

**Diagnóstico.**

```bash
helm -n aplicacion history <release>                       # qué revisión está desplegada y cuál era la anterior
kubectl -n aplicacion rollout status deployment/<svc> --timeout=30s
kubectl -n aplicacion get pods -l app.kubernetes.io/name=<svc> -L app.kubernetes.io/version
kubectl -n aplicacion describe pod <pod-nuevo> | sed -n '/Events/,$p'   # ErrImagePull, probe fallida
```

Con `maxUnavailable: 0`, mientras el pod nuevo no está listo los viejos siguen sirviendo: una imagen que no arranca no tumba el servicio, pero el despliegue no avanza.

**Corrección.**

```bash
helm -n aplicacion rollback <release> 0 --wait --timeout 5m    # 0 = revisión anterior
```

Si la versión la desplegó Jenkins, no hay que hacer nada: la etapa **Despliegue** del [`Jenkinsfile`](../../Jenkinsfile) corre [`desplegar.sh volver`](../../infra/jenkins/desplegar.sh) cuando un release no queda listo en 10 minutos o falla la prueba de humo, y devuelve los cuatro releases a la revisión que tenían. El registro del build dice cuál falló.

**Validación.** `helm -n aplicacion history <release>` muestra la revisión nueva como `rollback to N`; `rollout status` completo; errores de vuelta a la línea base en Grafana.

## 7. Latencia agregada a un servicio

**Síntoma.** El p95 de un método sube en Grafana; la fachada empieza a registrar `UT` (plazo de ruta vencido) o `UO` (rechazos por saturación) si las llamadas lentas se acumulan.

**Diagnóstico.**

```bash
kubectl -n plataforma logs deploy/fachada --since=5m | grep -E '"banderas":"(UT|UO|UH)"' | tail
kubectl -n aplicacion get deploy pagos -o jsonpath='{.spec.template.spec.containers[0].env}'   # PAGOS_LATENCIA
kubectl -n aplicacion get configmap pagos-entorno -o yaml | grep PAGOS_
kubectl top pods -n aplicacion                                                   # CPU al límite = latencia por CPU throttling
kubectl -n aplicacion get hpa                                                    # ¿está escalando?
```

**Qué debe pasar.** **[Aplicación]** Los deadlines del monolito cortan las llamadas lentas a Pagos (2 s), el circuit breaker se abre al pasar el 50 % de llamadas lentas y el bulkhead limita a 10 las llamadas simultáneas, así que las reservas y consultas no se frenan. La fachada rechaza al instante lo que supera sus límites en lugar de encolarlo.

**Corrección.** Quitar la causa: `helm -n aplicacion upgrade pagos charts/pagos --reuse-values --set entorno.PAGOS_LATENCIA=0s` (o el rollback de la falla 6). Si la latencia viene de CPU (`kubectl top` al límite y HPA en su máximo), el cuello es de capacidad: documentarlo, no subir el límite a ciegas.

**Validación.** p95 de vuelta bajo el objetivo del ADR de latencia; circuito cerrado otra vez **[Aplicación]**.

## 8. PostgreSQL o el nodo de datos caído

**Síntoma.** Todos los servicios salen de readiness a la vez (exigen su base) y la fachada responde `UNAVAILABLE` con bandera `UH`.

**Diagnóstico.**

```bash
kubectl -n datos get pods -o wide
kubectl -n datos describe pod postgres-0 | sed -n '/Events/,$p'
kubectl -n datos logs postgres-0 --tail=50
kubectl get node -l ticketera.io/datos=si
```

**Corrección.** Si el pod se reinició, vuelve solo con sus datos (PVC). Si el nodo de datos está cordonado, `kubectl uncordon` de ese nodo. Si el nodo está caído, la venta se detiene hasta que vuelva: es el límite documentado de esta topología (ADR-010). Nunca borrar el PVC `datos-postgres-0`.

**Validación.** `infra/verificar-plataforma.sh`, sección Datos.

## 9. Referencias rápidas

| Qué | Comando |
|---|---|
| Rutas de la fachada | `helm -n plataforma get values fachada -a \| sed -n '/^rutas/,/^[a-z]/p'` |
| Cambiar un método al servicio extraído | `helm -n plataforma upgrade fachada charts/fachada --reuse-values --set rutas.reservarAsiento.destino=inventario --wait` |
| Pausar un método (responde `UNAVAILABLE`) | `helm -n plataforma upgrade fachada charts/fachada --reuse-values --set rutas.reservarAsiento.destino=rechazar --wait` |
| Procedimiento del corte de Inventario y sus rollback | [infra/datos/postgres/corte/README.md](../../infra/datos/postgres/corte/README.md) |
| Procedimiento del corte de Pagos y sus rollback | [servicios/pagos/corte/README.md](../../servicios/pagos/corte/README.md) |
| Consola con `psql` 18 para el corte | `infra/datos/postgres/corte/consola-corte.sh crear`, luego `entrar`, y `borrar` al terminar. Para Pagos se agrega `pagos` al final |
| Logs de la migración de Inventario (hook) | `kubectl -n aplicacion logs job/inventario-migrar` (un Job exitoso se borra solo) |
| Corte de permisos del monolito (después de pasarlo a `grpc`) | `kubectl -n datos exec -i postgres-0 -- sh -s inventario revocar < infra/datos/postgres/corte/corte.sh` |
| Estado del corte | `kubectl -n datos exec -i postgres-0 -- sh -s inventario estado < infra/datos/postgres/corte/corte.sh` |
| Verificar clúster y plataforma | `infra/kubeadm/verificar-cluster.sh` y `infra/verificar-plataforma.sh` |
| Prueba de drain con evidencia | `CARGA_CMD='...' AUDITORIA_CMD='...' pruebas/drain/drenar_worker.sh <worker>` |
