# Runbook de operación

Qué hacer cuando llega una alerta de Ticketera o cuando se provoca una de las fallas de la calificación. Cada sección trae el síntoma, cómo confirmarlo, cómo corregirlo y en cuánto tiempo se nota. Los tiempos de las alertas salen de las pruebas de `promtool` ([`reglas/pruebas`](../infra/observabilidad/reglas/pruebas)) y del cálculo del [ADR-018](adr/ADR-018-slos-y-alertas.md). Hay que confirmarlos en el ensayo en GCP.

Las alertas llegan por correo (ver [Correo](#correo-que-no-llega)). Cada correo dice qué alerta es, en qué servicio, qué significa y qué sección de este documento mirar.

## Índice

| Alerta | Severidad | Se dispara a los… | Sección |
|---|---|---|---|
| `CompraConsumoRapido` | crítica | ~3,5 min de una falla fuerte | [ir](#compraconsumorapido) |
| `CompraConsumoLento` | advertencia | ~3 min de una falla fuerte; ~14 min con un 5 % de errores | [ir](#compraconsumolento) |
| `ReservaConsumoRapido` | crítica | ~4 min con todas las reservas lentas | [ir](#reservaconsumorapido) |
| `ReservaConsumoLento` | advertencia | ~3 min con todas las reservas lentas | [ir](#reservaconsumolento) |
| `ServicioCaido` | crítica | ~1 min 15 s | [ir](#serviciocaido) |
| `KafkaLagAlto` | advertencia | ~2 min 15 s con más de 100 mensajes | [ir](#kafkalagalto) |
| `AnomaliaDetectada` | advertencia | ~45 s con el puntaje alto; 80 a 95 s desde la falla | [ir](#anomaliadetectada) |
| `DetectorSinDatos` | advertencia | ~2 min 15 s | [ir](#detectorsindatos) |
| `NodoNoListo` | crítica | ~1 min 15 s después de `NotReady`; ~2 min desde que se apaga la VM | [ir](#nodonolisto) |
| `CertificadoNoListo` | crítica | ~2 min 15 s | [ir](#certificadonolisto) |

| Falla | Sección |
|---|---|
| Máquina apagada | [ir](#máquina-apagada) |
| Secret del certificado borrado | [ir](#secret-del-certificado-borrado) |
| Redirect de Keycloak cambiado | [ir](#redirect-de-keycloak-cambiado) |
| Latencia inyectada | [ir](#latencia-inyectada) |
| Drift del firewall | [ir](#drift-del-firewall) |
| Correo que no llega | [ir](#correo-que-no-llega) |

## Antes de empezar

Todo se hace desde el nodo de control, con `kubectl` de administrador.

```bash
kubectl -n observabilidad port-forward svc/monitoreo-grafana 3000:80                        # dashboards
kubectl -n observabilidad port-forward svc/monitoreo-kube-prometheus-prometheus 9090:9090   # Alerts y Targets
kubectl -n observabilidad port-forward svc/monitoreo-kube-prometheus-alertmanager 9093:9093 # silencios
kubectl -n observabilidad port-forward svc/jaeger 16686:16686                              # trazas
```

Dashboards de Grafana: `ticketera-slo` (SLO y presupuesto), `ticketera-red` (tasa, errores y duración por servicio, con sus logs), `ticketera-anomalia`, `ticketera-kafka` y `ticketera-nodos`.

Para seguir una compra se usa el `correlationId` en Loki o el `trace_id` en Jaeger:

```logql
{namespace="aplicacion"} | correlation_id="<id>"
```

Desde una línea de log, el campo `trace_id` abre la traza en Jaeger. Desde un span, "Logs for this span" abre sus logs en Loki.

**Silenciar mientras se corrige.** En Alertmanager (`localhost:9093`), "New Silence" con `alertname=<alerta>` y un comentario. Al terminar el silencio vuelve el correo si la alerta sigue activa.

## Alertas

### CompraConsumoRapido

**Síntoma.** Más del 12 % de las llamadas de la compra (`ReservarAsiento`, `CrearOrden`, `ConsultarOrden` y `CobrarOrden`) terminan con un error del servidor, en los últimos 5 minutos y en el último minuto. A ese ritmo, el presupuesto del día se acaba en 2 horas. Hay compradores que no pueden terminar.

**Cómo confirmarlo.**

1. `ticketera-slo`, panel "Llamadas de la compra por método": qué método y qué código fallan.
2. `ticketera-red` con ese servicio: errores por método y los logs de ERROR.
3. Un error de una compra en Loki, y su `trace_id` en Jaeger: qué llamada falló primero.

| Código que más aparece | Causa probable |
|---|---|
| `Unavailable` en `CobrarOrden` | Pagos caído o con fallas inyectadas (`PAGOS_FALLAS_PORCENTAJE`) |
| `DeadlineExceeded` en `ReservarAsiento` | Inventario esperando a la base: bloqueos o falta de conexiones |
| `ResourceExhausted` | Un servicio llegó a su límite de llamadas simultáneas: mucha carga o un servicio de abajo lento |
| `Internal` o `Unknown` | Excepción no esperada: buscar el stack trace en Loki |

**Cómo corregirlo.** Según la causa:

- Falla inyectada: `helm -n aplicacion rollback pagos --wait`.
- Despliegue reciente: el pipeline vuelve atrás solo si falla la prueba de humo. Si no, `helm -n aplicacion rollback <release> 0 --wait`.
- Base: `kubectl -n datos get cluster postgres` y la sección [Máquina apagada](#máquina-apagada).

**En cuánto se nota.** Unos 3,5 minutos después de que empiezan las fallas: 2,5 minutos para que la ventana de 5 minutos pase el 12 % (con un 25 % de errores) y 1 minuto sostenido. Se resuelve unos 5 minutos después de corregir, cuando la ventana de 5 minutos baja del umbral. Mientras está activa, `CompraConsumoLento` no manda correo.

### CompraConsumoLento

**Síntoma.** Más del 2 % de las llamadas de la compra fallan por el servidor en los últimos 30 minutos y en los últimos 5. No es una caída: el presupuesto se acaba en unas 12 horas.

**Cómo confirmarlo.** Igual que en [CompraConsumoRapido](#compraconsumorapido). Con pocos errores suele ser un solo método o una sola réplica: en `ticketera-red`, "Respuestas por código" y "Pods que responden al scrape".

**Cómo corregirlo.** Si es una réplica: `kubectl -n aplicacion delete pod <pod>` para que el Deployment la reemplace. Si es un método, se busca el error en Loki y se corrige en el código.

**En cuánto se nota.** Con un 5 % de errores constante, unos 14 minutos: 12 minutos para que la ventana de 30 minutos pase el 2 % y 2 minutos sostenido. Con una falla fuerte, unos 3 minutos. Se resuelve unos 5 minutos después de corregir.

### ReservaConsumoRapido

**Síntoma.** Más del 60 % de las llamadas a `ReservarAsiento` tardan más de 0,5 s dentro de Inventario, en los últimos 5 minutos y en el último. Elegir un asiento se siente detenido.

**Cómo confirmarlo.**

1. `ticketera-slo`, "p95 de ReservarAsiento", y `ticketera-red` con `inventario`.
2. Una reserva lenta en Jaeger: el span de servidor de `ReservarAsiento` dice cuánto esperó. Si no hay span hijo lento, la espera está en la base.
3. Bloqueos en la base:

```bash
P=$(kubectl -n datos get cluster postgres -o jsonpath='{.status.currentPrimary}')
kubectl -n datos exec "$P" -- psql -d inventario -c \
  "SELECT pid, state, wait_event_type, now() - query_start AS espera, left(query, 80) FROM pg_stat_activity WHERE datname = 'inventario' ORDER BY espera DESC NULLS LAST LIMIT 10"
```

**Cómo corregirlo.** Un bloqueo que no se suelta se corta con `SELECT pg_terminate_backend(<pid>)`. Si es CPU, `kubectl -n aplicacion get hpa`: el HPA de Inventario debería sumar réplicas.

**En cuánto se nota.** Con todas las reservas lentas, unos 4 minutos: 3 minutos para que la ventana de 5 minutos pase el 60 % y 1 minuto sostenido.

### ReservaConsumoLento

**Síntoma.** Más del 10 % de las reservas tardan más de 0,5 s en los últimos 30 minutos y en los últimos 5.

**Cómo confirmarlo y corregirlo.** Igual que en [ReservaConsumoRapido](#reservaconsumorapido).

**En cuánto se nota.** Con todas las reservas lentas, unos 3 minutos: 3 minutos para pasar el 10 % en 30 minutos, que se cruzan a la vez con los 2 minutos sostenidos. Con una de cada cinco reservas lenta (20 %), unos 17 minutos.

### ServicioCaido

**Síntoma.** Ningún pod de `monolito`, `inventario`, `pagos`, `fachada` o `detector` responde al scrape, o el servicio no tiene pods. En `cliente-web`, que no expone métricas, el Deployment se quedó sin réplicas disponibles.

**Cómo confirmarlo.**

```bash
kubectl -n aplicacion get deploy,pods -l app.kubernetes.io/name=<servicio> -o wide   # fachada: -n plataforma
kubectl -n aplicacion describe pod <pod>                                             # eventos: imagen, sondas, OOMKilled
kubectl -n aplicacion logs <pod> --previous
```

En Prometheus, Status → Targets dice si el pod existe pero no contesta.

**Cómo corregirlo.**

- Imagen que no arranca: `helm -n aplicacion rollback <release> 0 --wait`.
- Escalado a cero: `kubectl -n aplicacion scale deploy/<servicio> --replicas=2`.
- Sin nodo donde caber: [Máquina apagada](#máquina-apagada).

**En cuánto se nota.** Unos 75 segundos después de que el último pod deja de responder: el siguiente scrape (15 s) y 1 minuto sostenido. Se resuelve con el primer scrape bueno.

### KafkaLagAlto

**Síntoma.** El grupo `ordenes-saga` del monolito tiene más de 100 mensajes sin leer en un tópico (`pago-aprobado`, `pago-rechazado` o `reserva-expirada`) durante 2 minutos. Las órdenes quedan en `PAGO_APROBADO` sin boleto, aunque el pago ya pasó.

**Cómo confirmarlo.** En `ticketera-kafka`, el lag por partición dice si es una sola partición. Después:

```bash
kubectl -n aplicacion logs deploy/monolito | grep -i saga | tail -20
kubectl -n plataforma exec ticketera-doble-0 -- /opt/kafka/bin/kafka-consumer-groups.sh \
  --bootstrap-server localhost:9092 --describe --group ordenes-saga
```

Un `-1` en el lag no es lag: la partición todavía no tiene offset confirmado. La alerta no lo suma. Si dura mucho en un tópico con mensajes, el grupo nunca confirmó y hay que revisar el consumidor.

**Cómo corregirlo.**

- Monolito caído: [ServicioCaido](#serviciocaido).
- La Saga reintenta un evento porque Inventario no responde (el log dice "se volverá a leer"): se arregla Inventario y el lag baja solo.
- Un broker caído: [Máquina apagada](#máquina-apagada).

**En cuánto se nota.** 2 minutos y 15 segundos después de pasar los 100 mensajes. Un pico de una venta flash que se lee en menos de 2 minutos no avisa.

### AnomaliaDetectada

**Síntoma.** El puntaje del Random Cut Forest para un servicio (`objetivo`) pasó su umbral durante 30 segundos. La latencia, los errores o el tráfico se salen de lo normal, aunque el SLO quizá todavía no se esté gastando.

**Cómo confirmarlo.** En `ticketera-anomalia`, "Qué señal explica el puntaje" dice si es latencia, errores o tráfico. Después se va a `ticketera-red` con ese servicio. El umbral y su cálculo están en el [ADR-022](adr/ADR-022-umbral-del-detector.md).

**Cómo corregirlo.** Según la señal:

- Latencia: [Latencia inyectada](#latencia-inyectada).
- Errores: [CompraConsumoRapido](#compraconsumorapido).
- Tráfico que cae sin errores: la gente no llega. Puede ser el borde ([Drift del firewall](#drift-del-firewall), [Secret del certificado borrado](#secret-del-certificado-borrado)) o el inicio de sesión ([Redirect de Keycloak cambiado](#redirect-de-keycloak-cambiado)).

Un despliegue puede subir el puntaje un momento. El umbral se calculó con despliegues incluidos, pero solo para `pagos`.

**En cuánto se nota.** Entre 80 y 95 segundos desde la falla, según la prueba en vivo del ADR-022. Se resuelve cuando el puntaje baja del umbral.

### DetectorSinDatos

**Síntoma.** El detector no hace una consulta correcta a Prometheus hace más de 60 segundos, o no hay métrica del detector. Sin lecturas no hay puntaje, y un detector detenido parece "todo normal".

**Cómo confirmarlo.**

```bash
kubectl -n aplicacion get pods -l app.kubernetes.io/name=detector
kubectl -n aplicacion logs deploy/detector | tail -20     # error al consultar Prometheus
```

**Cómo corregirlo.** Si Prometheus no está: [Máquina apagada](#máquina-apagada). Si el detector está en cero: `kubectl -n aplicacion scale deploy/detector --replicas=1`. Si no resuelve la dirección de Prometheus, se revisa que el release se llame `monitoreo`.

**En cuánto se nota.** Unos 2 minutos y 15 segundos desde la última consulta buena: 60 segundos de margen y 1 minuto sostenido. Si se borra el detector, 1 minuto después de que su serie deja de existir.

### NodoNoListo

**Síntoma.** Un nodo dejó de estar `Ready`: la VM se apagó, se quedó sin red o el kubelet no responde.

**Cómo confirmarlo.**

```bash
kubectl get nodes
kubectl describe node <nodo> | sed -n '/Conditions/,/Addresses/p'
gcloud compute instances list --filter="name=<nodo>"     # TERMINATED si se apagó
```

**Cómo corregirlo.** [Máquina apagada](#máquina-apagada).

**En cuánto se nota.** Kubernetes marca el nodo `NotReady` unos 40 a 50 segundos después de perder el kubelet. La alerta llega 1 minuto y 15 segundos después: unos 2 minutos desde que se apaga la VM.

### CertificadoNoListo

**Síntoma.** El Certificate `borde/ticketera-tls` está en `Ready=False` o `Unknown` hace 2 minutos. Si además falta el Secret, el navegador avisa que el sitio no es seguro.

**Cómo confirmarlo.**

```bash
kubectl -n borde get certificate,certificaterequest,order,challenge
kubectl -n borde describe certificate ticketera-tls
```

**Cómo corregirlo.** [Secret del certificado borrado](#secret-del-certificado-borrado). Un emisor equivocado se corrige volviendo a correr `ansible-playbook borde.yml`.

**En cuánto se nota.** 2 minutos y 15 segundos. Una reemisión normal tarda unos 20 segundos y no avisa.

## Fallas

### Máquina apagada

**Síntoma.** Llega `NodoNoListo`. Según lo que corría en esa VM, puede llegar también `ServicioCaido` (si un servicio tenía todas sus réplicas ahí), `KafkaLagAlto` o `CompraConsumoRapido` mientras PostgreSQL cambia de primario.

**Cómo confirmarlo.**

```bash
kubectl get nodes
kubectl get pods -A -o wide --field-selector spec.nodeName=<nodo>
kubectl -n datos get cluster postgres          # primario actual
kubectl -n observabilidad get pods -o wide     # dónde quedó Prometheus
```

**Ojo con Prometheus y Alertmanager.** Tienen disco `local-path`, así que no se mueven de nodo. Si se apaga el worker donde están, no hay alertas hasta que vuelve, y la de ese mismo nodo no puede llegar. Antes del ensayo se mira en qué worker están y se apaga otro, o se cuenta con ese hueco.

**Cómo corregirlo.** Se enciende la VM desde el código (`terraform apply`), como dice el [ensayo de Plataforma](plataforma-ensayo.md), sección 3.4. Con más de 5 minutos apagada, Kubernetes recrea los pods de los Deployment en otros workers. Los que tienen volumen en esa VM esperan.

**En cuánto se nota.** `NodoNoListo` a los ~2 minutos. La venta se recupera cuando CloudNativePG promueve la réplica. Los tiempos medidos van en el ensayo.

### Secret del certificado borrado

**Síntoma.** El navegador avisa que el sitio no es seguro, y `openssl s_client` muestra `TRAEFIK DEFAULT CERT`. Si cert-manager emite rápido, no llega ninguna alerta. Si la emisión se traba, llega `CertificadoNoListo`.

**Cómo confirmarlo.**

```bash
kubectl -n borde get secret ticketera-tls                 # NotFound
kubectl -n borde describe certificate ticketera-tls       # "Issuing certificate as Secret does not exist"
```

**Cómo corregirlo.** cert-manager pide uno nuevo solo, y gasta una de las 5 emisiones semanales. Si en 5 minutos no vuelve: `fase3/infra/borde/respaldo-tls.sh restaurar`, que no gasta emisiones ([README del borde](../infra/borde/README.md)).

**En cuánto se nota.** El error del navegador, a los 2 segundos. `CertificadoNoListo`, solo si pasan 2 minutos sin certificado.

**Ensayo de la alerta sin tocar el sitio.** Se cambia el emisor por uno que no existe. El Secret queda y Traefik sigue sirviendo el certificado bueno:

```bash
kubectl -n borde patch certificate ticketera-tls --type merge -p '{"spec":{"issuerRef":{"name":"ensayo-no-existe"}}}'
# a los ~2 min 15 s llega CertificadoNoListo
cd fase3/infra/ansible && ansible-playbook borde.yml      # devuelve el emisor
```

### Redirect de Keycloak cambiado

**Síntoma.** Al iniciar sesión, Keycloak muestra `Invalid parameter: redirect_uri` y no vuelve al sitio. **Ninguna alerta lo detecta directamente:** los servicios siguen bien. Con el tiempo cae el tráfico de compras, y eso puede subir el puntaje del detector (`AnomaliaDetectada`, señal de tráfico).

**Cómo confirmarlo.** En Grafana, Explore con Loki:

```logql
{namespace="plataforma", app="keycloak"} |= "redirect_uri"
```

**Cómo corregirlo.** `cd fase3/infra/ansible && ansible-playbook borde.yml`. La tarea "Devolver redirecciones y orígenes a los del sitio" deja el cliente como en el código ([README del borde](../infra/borde/README.md)).

**En cuánto se nota.** En el primer inicio de sesión. Sin compras no hay alerta.

### Latencia inyectada

**Síntoma.** Con `PAGOS_LATENCIA` (por ejemplo, 400 ms), cada cobro tarda más. Llega `AnomaliaDetectada` con `objetivo=pagos` y señal de latencia. El SLO de la compra no se gasta mientras el cobro termine dentro de su plazo. El de `ReservarAsiento` tampoco, porque reservar no llama a Pagos.

**Cómo confirmarlo.** En `ticketera-red` con `pagos`, "Duración p95". En Jaeger, el span `CobrarOrden` del servidor de Pagos dura lo inyectado.

```bash
kubectl -n aplicacion get deploy pagos -o jsonpath='{.spec.template.spec.containers[0].env}' ; echo
kubectl -n aplicacion get configmap -l app.kubernetes.io/name=pagos -o yaml | grep PAGOS_
```

**Cómo corregirlo.** `helm -n aplicacion rollback pagos --wait`.

**En cuánto se nota.** `AnomaliaDetectada` entre 80 y 95 segundos después, con tráfico constante de al menos 0,5 llamadas por segundo ([ADR-022](adr/ADR-022-umbral-del-detector.md)).

### Drift del firewall

**Síntoma.** Si el cambio cierra el 80 o el 443, la gente no llega al sitio: cae el tráfico sin errores y puede llegar `AnomaliaDetectada` por tráfico. Si el cambio abre algo, no se ve en ninguna métrica. El clúster no ve el firewall de GCP: **ninguna alerta lo detecta.**

**Cómo confirmarlo.** `terraform -chdir=fase3/infra/terraform/produccion plan` muestra el cambio en una regla existente. Una regla nueva creada a mano no aparece en el plan: hay que buscarla con `gcloud compute firewall-rules list`.

**Cómo corregirlo.** `terraform apply` del plan revisado, y borrar la regla manual con `gcloud compute firewall-rules delete`. Detalle en el [ensayo de Plataforma](plataforma-ensayo.md), sección 3.6.

**En cuánto se nota.** Solo cuando alguien corre `terraform plan`.

### Correo que no llega

**Síntoma.** Prometheus muestra una alerta en `firing` (Alerts), pero no llega el correo.

**Cómo confirmarlo.**

1. En Alertmanager (`localhost:9093`), ¿está la alerta? Si no está, Prometheus no llega a Alertmanager: `kubectl -n observabilidad get alertmanager,pods`.
2. ¿Está silenciada o inhibida? Mientras está activo el consumo rápido de un SLO, el lento no manda correo.
3. Los logs de Alertmanager dicen por qué falló el envío:

```bash
kubectl -n observabilidad logs alertmanager-monitoreo-kube-prometheus-alertmanager-0 -c alertmanager | grep -i -E "notify|smtp|email" | tail
```

| Mensaje | Causa |
|---|---|
| `535 5.7.8 Username and Password not accepted` | Contraseña de aplicación equivocada o revocada, o la cuenta no tiene la verificación en dos pasos que pide la contraseña de aplicación |
| `dial tcp ...:587: i/o timeout` | El nodo no tiene salida al puerto 587 |
| `x509` o `tls` | El servidor no ofrece STARTTLS en ese puerto |
| Ningún error | El correo salió: revisar la carpeta de spam del destinatario |

**Cómo corregirlo.** Se corrige `observabilidad.env` (las variables `CORREO_*`) y se vuelve a correr `instalar.sh --rotar`. Así se reemplaza el Secret de la contraseña. El de la configuración se reemplaza en cada corrida. El operador regenera la configuración y Alertmanager la recarga sin reiniciarse, en uno o dos minutos.

**En cuánto se nota.** El primer correo de un grupo sale 30 segundos después de la alerta (`group_wait`). Los siguientes cambios del grupo, cada 5 minutos. Una alerta que sigue activa se repite cada 2 horas si es crítica y cada 12 si es advertencia. Al resolverse, llega otro correo con `[RESUELTA]` en el asunto.

### Probar el envío

Se manda una alerta de prueba directo a Alertmanager, sin tocar los servicios:

```bash
kubectl -n observabilidad port-forward svc/monitoreo-kube-prometheus-alertmanager 9093:9093 &
amtool alert add PruebaDeCorreo equipo=ticketera severity=advertencia servicio=prueba \
  --annotation=resumen="Prueba del envío de correo" \
  --annotation=significado="No es una falla: comprueba que las alertas llegan" \
  --annotation=runbook="fase3/docs/operacion-runbook.md#probar-el-envío" \
  --alertmanager.url=http://localhost:9093
# llega a los ~30 s con [ALERTA] en el asunto
amtool alert add PruebaDeCorreo equipo=ticketera severity=advertencia servicio=prueba \
  --end="$(date -u +%Y-%m-%dT%H:%M:%SZ)" --alertmanager.url=http://localhost:9093
# llega otro con [RESUELTA], a los ~5 min (group_interval)
```

Sin `amtool` en el nodo de control, se usa el del pod: `kubectl -n observabilidad exec alertmanager-monitoreo-kube-prometheus-alertmanager-0 -c alertmanager -- amtool alert add ... --alertmanager.url=http://localhost:9093`.
