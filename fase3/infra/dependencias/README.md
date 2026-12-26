# Dependencias: PostgreSQL con réplica, Kafka, Keycloak y MLflow (T13)

Instala en el clúster de GCP lo que las aplicaciones necesitan antes de arrancar: almacenamiento local-path, metrics-server, PostgreSQL con réplica (CloudNativePG), Redis, Kafka con Strimzi, Schema Registry, Keycloak y MLflow. Lo instala el playbook [`dependencias.yml`](../ansible/dependencias.yml) desde el control.

Los manifiestos de la Fase 2 no se copian: cada carpeta es un overlay de kustomize que lee el archivo de `fase2/infra` y le aplica solo lo que cambia en la Fase 3. Las [pruebas](pruebas/test_dependencias.py) comparan el resultado con la Fase 2 (misma versión de PostgreSQL y mismos parámetros, mismos tópicos, mismo realm, mismos esquemas).

| Carpeta o archivo | Qué es |
|---|---|
| [`namespaces/`](namespaces/kustomization.yaml) | Los cinco namespaces de la Fase 2 y `cnpg-system`, con su nivel de Pod Security |
| [`complementos/`](complementos/kustomization.yaml) | local-path v0.0.39 (clase por defecto) y metrics-server v0.9.1, copias sin cambios de los archivos oficiales |
| [`cnpg-valores.yaml`](cnpg-valores.yaml), [`strimzi-valores.yaml`](strimzi-valores.yaml) | Operadores con Helm: CloudNativePG 1.31.0 (chart 0.30.0) y Strimzi 1.4.0 |
| [`datos/`](datos/kustomization.yaml) | Clúster [`postgres`](datos/postgres.yaml) de dos instancias, Job [`postgres-bases`](datos/postgres-bases.yaml) (bases y roles de la Fase 2), Redis y políticas de red |
| [`kafka/`](kafka/kustomization.yaml) | Kafka KRaft de tres nodos y los tópicos de la Fase 2: un broker por worker |
| [`esquemas/`](esquemas/kustomization.yaml) | Schema Registry y el Job que registra los esquemas Avro |
| [`keycloak/`](keycloak/kustomization.yaml) | Keycloak con el realm de la Fase 1, detrás de Traefik (T14) y sin NodePort |
| [`mlflow/`](mlflow/mlflow.yaml) | MLflow 3.18.2 para el detector de Aplicación: base en PostgreSQL y artefactos en un volumen |
| [`monitoreo/`](monitoreo/podmonitor-postgres.yaml) | PodMonitor de PostgreSQL para el Prometheus de Operación (opcional) |
| [`secretos.sh`](secretos.sh) | Crea los Secrets que falten: los de la Fase 2 con su script y el de MLflow |
| [`probar.sh`](probar.sh) | Pruebas sin clúster |

## Qué cambia respecto de la Fase 2

En la Fase 2 todos los datos vivían en el nodo de control (ADR-010): apagarlo dejaba la venta sin base. En la Fase 3 el control no lleva datos y cada componente con estado tiene su propia forma de sobrevivir a una VM apagada. Tener réplicas o un volumen persistente no basta: la tabla siguiente dice qué mecanismo hace que sobreviva.

| Componente | Fase 2 | Fase 3 |
|---|---|---|
| PostgreSQL | StatefulSet de una instancia en el control | CloudNativePG: primario y réplica síncrona en workers distintos, con failover automático. El Service `postgres-rw` siempre apunta al primario |
| Kafka | Tres brokers, uno en el control | Tres brokers, uno por worker (antiafinidad obligatoria). Replicación 3, mínimo 2 en sincronía, sin elección sucia |
| Redis | En el control | En un worker. Sigue sin réplica: la venta funciona sin él (ADR-005) |
| Keycloak | NodePort 30180, emisor `http://` | Detrás de Traefik en `https://auth.<dominio>`, `KC_PROXY_HEADERS=xforwarded`, sin NodePort |
| Direcciones | `direcciones.sh` a mano | El rol escribe `plataforma-direcciones` y `keycloak-publico` con el dominio de Terraform |
| MLflow | No existía | Nuevo, solo dentro del clúster |
| local-path y metrics-server | `instalar.sh` del clúster | Este rol (T11 ya no los instala) |

`postgres.datos.svc`, el nombre de la Fase 2, sigue existiendo: el operador lo mantiene apuntando al primario, igual que `postgres-rw`. Los scripts de la Fase 2 que lo usan, como `verificar-plataforma.sh`, siguen sirviendo.

## Instalación

Va después de `sitio.yml` y `accesos.yml`, y antes de `borde.yml`.

```bash
cd infra/ansible
export USUARIO_OS_LOGIN=<usuario de OS Login>
ansible-playbook dependencias.yml                    # todo; la primera vez tarda unos 20 minutos
ansible-playbook dependencias.yml --tags keycloak    # repetir una sola parte
ansible-playbook dependencias.yml --tags monitoreo -e dependencias_monitoreo=true   # cuando exista kube-prometheus-stack
```

Etiquetas: `base` (namespaces y complementos), `secretos`, `operadores`, `datos`, `kafka`, `esquemas`, `direcciones`, `keycloak`, `mlflow` y `monitoreo`. Cada parte espera a que la anterior esté lista: el Job de bases necesita PostgreSQL, Schema Registry necesita Kafka, y Keycloak y MLflow necesitan sus bases.

**Secrets.** El rol crea solo los que faltan y nunca muestra un valor. Usa el mismo script de la Fase 2, que genera al azar las contraseñas que no vengan en su archivo `.env`. Para fijar valores propios, se corre antes `fase2/infra/secretos/crear-secretos.sh` desde una máquina con kubectl y su `secretos.env`. La contraseña del rol `mlflow` va en dos Secrets `mlflow-bd` con el mismo valor: uno en `datos` (CloudNativePG crea el rol con él) y otro en `plataforma` (lo usa MLflow).

**Keycloak.** La primera instalación arranca una sola réplica, para que una sola importe el realm, y después sube a dos, como hacía `fase2/infra/plataforma/instalar.sh`.

**Segunda corrida.** Un Job terminado no se puede modificar. Si cambia su script, el rol borra el Job y lo vuelve a crear: el script de bases y el de esquemas solo crean lo que falta.

## Qué pasa si se apaga una VM

| Componente | Copias | Se apaga un worker | Cuando la VM vuelve |
|---|---|---|---|
| PostgreSQL | 2, en workers distintos | Si es el del primario, el operador promueve la réplica. Kubernetes tarda unos 50 s en marcar el pod como no listo, más 15 s del lease: alrededor de un minuto sin escrituras. Si es el de la réplica, el primario sigue solo | La instancia vuelve como réplica y se pone al día sola |
| Operador CloudNativePG | 2, en workers distintos | La otra copia toma el liderazgo en unos 15 s y hace el failover | — |
| Kafka | 3 brokers, uno por worker | Quedan 2: hay quorum de KRaft (2 de 3) y se sigue escribiendo (mínimo 2 en sincronía). Los líderes de partición pasan a los otros brokers | El broker vuelve y se pone al día. Su volumen está en esa VM: no puede arrancar en otra |
| Schema Registry, Keycloak | 2, preferentemente en workers distintos | La otra copia atiende. El Service saca al pod caído cuando el nodo pasa a `NotReady`. A los 5 minutos Kubernetes crea el reemplazo en otro worker | — |
| Operador Strimzi | 1 | Kafka sigue funcionando; solo se detiene la reconciliación hasta que el operador se mueve a otro worker (5 minutos) | — |
| Redis | 1, con volumen en su worker | Sin Redis hasta que vuelve la VM. La venta sigue: el timeout es de 500 ms y la base es la barrera (ADR-005) | Vuelve con sus datos |
| MLflow | 1, con volumen en su worker | Sin MLflow hasta que vuelve la VM. No está en la ruta de compra ni en la de alertas | Vuelve con su historial |

**Control apagado.** Las aplicaciones y los datos siguen funcionando: el control no lleva datos. Mientras no vuelve, no hay failover: el operador necesita la API de Kubernetes para promover la réplica. Tampoco se pueden desplegar cambios.

**Dos fallas seguidas.** Mientras las dos instancias de PostgreSQL están vivas, la replicación es síncrona: una transacción confirmada ya está en las dos, y el failover no pierde reservas confirmadas. Si la réplica está caída, el primario sigue escribiendo solo (`dataDurability: preferred`). Si en ese lapso también cae el primario, se pierden las escrituras que la réplica no alcanzó a recibir. Se eligió así para no detener la venta cada vez que la réplica se reinicia.

## Capacidad

Requests de lo que queda corriendo (los Job terminan y liberan lo suyo). Los workers ofrecen 5,4 CPU y unos 45 GiB en total (2 vCPU y 16 GB cada uno, menos lo que reserva el kubelet).

| Componente | Copias | CPU | Memoria |
|---|---|---|---|
| Kafka (brokers) | 3 | 750m | 3 GiB |
| PostgreSQL | 2 | 500m | 1 GiB |
| Keycloak | 2 | 200m | 1,5 GiB |
| Schema Registry | 2 | 200m | 1 GiB |
| Operador Strimzi y operador de tópicos | 1 + 1 | 150m | 640 MiB |
| Operador CloudNativePG | 2 | 100m | 256 MiB |
| Redis | 1 | 100m | 128 MiB |
| MLflow | 1 | 100m | 512 MiB |
| metrics-server | 1 | 100m | 200 MiB |
| **Total T13** | | **2,2 CPU** | **8,2 GiB** |

Con el borde (T14, 0,2 CPU) y los servicios de la Fase 2 (1,3 CPU) quedan unas 1,7 CPU para la observabilidad, Jenkins, el detector y el cliente web (0,2 menos si CoreDNS corre en los workers). La memoria sobra. Si falta CPU, lo primero que se puede bajar son las segundas réplicas de Keycloak y Schema Registry. PostgreSQL y Kafka no se tocan: de sus copias depende sobrevivir a una VM.

Disco: cada worker tiene 50 GB. En el peor caso un worker lleva un broker (10 GiB), una instancia de PostgreSQL (10 GiB), MLflow (5 GiB) y Redis (1 GiB). local-path no limita el tamaño: son reservas, no espacio usado.

## Verificación

```bash
kubectl get nodes                                            # 3 workers Ready
kubectl -n datos get cluster postgres                        # 2/2 instancias, "Cluster in healthy state"
kubectl -n datos get pods -L cnpg.io/instanceRole -o wide    # un primary y un replica, en workers distintos
kubectl -n datos get job postgres-bases                      # Complete
kubectl -n plataforma get kafka,kafkanodepool,kafkatopic     # Ready; un broker por worker
kubectl -n plataforma get deploy schema-registry keycloak mlflow
kubectl -n plataforma port-forward svc/mlflow 5000:5000      # interfaz de MLflow en http://localhost:5000
kubectl -n plataforma top pod -l app.kubernetes.io/name=mlflow   # memoria por debajo de 1 GiB
```

Réplica síncrona, desde el primario:

```bash
P=$(kubectl -n datos get cluster postgres -o jsonpath='{.status.currentPrimary}')
kubectl -n datos exec "$P" -c postgres -- psql -Atc "select application_name, sync_state from pg_stat_replication"
# postgres-2|quorum   (method: any)
```

## Pruebas de recuperación

Se hacen en GCP (T15) y se registran con hora y resultado, con el guion de [`plataforma-ensayo.md`](../../docs/plataforma-ensayo.md) y su script de evidencia. Entre paréntesis, el escenario del guion que la cubre. `evidencia.sh datos`, antes y después, guarda lo que se compara: reservas, auditoría de sobreventa, réplicas, Kafka, Redis y MLflow.

1. **Failover de PostgreSQL.** Con la venta en uso, se apaga la VM del primario. Se mide el tiempo hasta que `currentPrimary` cambia y la venta vuelve a escribir, y se cuenta que no falte ninguna reserva confirmada (3.4; la 3.2 lo prueba borrando solo el pod).
   ```bash
   kubectl -n datos get pod "$P" -o jsonpath='{.spec.nodeName}'   # worker del primario
   kubectl -n datos get cluster postgres -w                      # en otra terminal
   ```
2. **Vuelta de la VM.** La instancia vieja vuelve como réplica: `kubectl -n datos get pods -L cnpg.io/instanceRole` (3.4).
3. **Kafka con un worker apagado.** La venta sigue publicando: el lag de los consumidores no crece sin límite y los tópicos siguen con 2 réplicas en sincronía (`kubectl -n plataforma get kafkatopic`). En la 3.4, `datos vm-caida durante` guarda las particiones atrasadas y el lag.
4. **Persistencia.** Se borran los pods de Redis y MLflow, y los de PostgreSQL de a uno. Al volver conservan sus datos: las reservas, el experimento de MLflow y sus artefactos (3.7 y 3.2).

## Operación

**Mantenimiento de un worker.** `kubectl drain <worker> --ignore-daemonsets --delete-emptydir-data`. Si ahí está el primario, el operador hace primero un switchover a la réplica. Los pods con volumen local-path (réplica de PostgreSQL, broker, Redis o MLflow) quedan en Pending hasta `kubectl uncordon <worker>`.

**Worker perdido para siempre.** Las instancias que tenían el volumen en ese nodo no pueden arrancar en otro. Para PostgreSQL se borra su volumen y su pod, y el operador crea una instancia nueva copiando el primario:

```bash
kubectl -n datos delete pvc <instancia> && kubectl -n datos delete pod <instancia>
```

Kafka sigue con los otros dos nodos (quorum de KRaft 2 de 3). Reponer el tercero sin su disco no es automático: también es controlador de KRaft, y se sigue el procedimiento de Strimzi para reemplazar un nodo. Redis y MLflow empiezan vacíos.

**Cambiar la contraseña de MLflow.** Se borran los dos Secrets y el rol crea otros con un valor nuevo. CloudNativePG cambia la contraseña del rol en la base, y MLflow la lee al reiniciarse:

```bash
kubectl -n datos delete secret mlflow-bd && kubectl -n plataforma delete secret mlflow-bd
ansible-playbook dependencias.yml --tags secretos
kubectl -n plataforma rollout restart deployment/mlflow
```

**Cambiar el dominio** (por ejemplo a nip.io, plan B de T14). `ansible-playbook dependencias.yml --tags direcciones,keycloak -e dominio=<nuevo>` actualiza las direcciones y reinicia Keycloak. Los servicios leen `plataforma-direcciones` al arrancar: también hay que reiniciarlos.

## Para Operación y Aplicación

| Qué | Dónde |
|---|---|
| PostgreSQL (escritura) | `postgres-rw.datos.svc.cluster.local:5432` (`POSTGRES_HOST` en `plataforma-direcciones`) |
| PostgreSQL (solo lectura, réplica) | `postgres-ro.datos.svc.cluster.local:5432` |
| MLflow | `http://mlflow.plataforma.svc.cluster.local:5000` (`MLFLOW_TRACKING_URI`), desde `aplicacion` y `plataforma`. Cliente 3.18.x |
| Métricas de PostgreSQL | Puerto `metrics` (9187) de cada instancia. PodMonitor con `dependencias_monitoreo=true` (rol primary o replica en la etiqueta `rol`) |
| Métricas de Kafka | `fase2/infra/observabilidad/podmonitor-kafka.yaml`, sin cambios |

El detector no depende de MLflow para atender: lo consulta al arrancar y, si no responde, usa el modelo que trae su imagen. Si la VM de MLflow se apaga, MLflow no está hasta que vuelve.

## Decisiones

| Decisión | Por qué | Descartado |
|---|---|---|
| CloudNativePG con dos instancias | Failover automático en alrededor de un minuto, sin intervención. Cada instancia en su worker con su disco local | Disco de red de GCP que se vuelve a montar en otro nodo: necesita el driver CSI de GCE con una cuenta de servicio y su costo, y el disco tarda minutos en soltarse de la VM caída |
| Réplica síncrona `any 1`, `preferred` | Ninguna reserva confirmada se pierde en un failover, y la venta no se detiene si la réplica se reinicia | `required`: la venta se detiene cada vez que falta la réplica. Asíncrona: un failover puede perder reservas ya confirmadas |
| Dos instancias y no tres | Con tres workers, una tercera instancia compite por CPU con Kafka y los servicios. Dos ya sobreviven a una VM apagada | Tres instancias |
| Operador con dos copias en workers distintos | Si la única copia estuviera en el worker del primario, el failover esperaría 5 minutos a que Kubernetes la moviera | Una copia |
| Redis y MLflow sin réplica | Ninguno está en la ruta de compra. Una réplica de Redis con failover (Sentinel) agrega tres procesos para un caché opcional | Redis con Sentinel, MLflow con dos réplicas y un almacén de artefactos compartido |
| Overlays de kustomize sobre `fase2/infra` | Un solo manifiesto por componente; las pruebas muestran qué cambia | Copiar los manifiestos a la Fase 3 |
| MLflow con la imagen `-full` | Es la que trae el driver de PostgreSQL | La imagen base, que solo sirve con SQLite |
| MLflow 3.18.2 | Último parche de la serie anterior. La 3.19.0 salió el 21/12 y todavía no tiene correcciones | 3.19.0 |
| MLflow con un proceso y sin ejecutor de trabajos | El ejecutor, activo por defecto, solo sirve a funciones de GenAI (evaluación con LLM, scorers, prompts). Levanta un proceso por tipo de trabajo, y con él MLflow pasó de 1,1 GiB en la prueba de Aplicación. Sin él y con un proceso usó unos 410 MiB. Un proceso alcanza para un detector que consulta al arrancar | Los 4 procesos por defecto con el ejecutor activo, que obligan a reservar más de 1 GiB para algo que no se usa |

## Límites

- **Sin respaldo fuera del clúster.** Si se pierden a la vez las dos VM con PostgreSQL, se pierden los datos. Un respaldo a Cloud Storage (plugin Barman Cloud de CloudNativePG) necesita un bucket y la aprobación del equipo.
- **Volúmenes atados a su VM.** local-path guarda en el disco de cada nodo: un pod con volumen solo arranca en su nodo. Por eso la alta disponibilidad viene de tener copias en workers distintos, no del volumen.
- **Borrar un PVC borra sus datos** (`reclaimPolicy: Delete` de local-path).
- **El control** no tiene réplica (T11). Mientras está apagado no hay failover.

## Pruebas

```bash
infra/dependencias/probar.sh   # 43 pruebas sin clúster, shellcheck y render de los dos charts si hay helm
infra/ansible/probar.sh        # sintaxis y ansible-lint de los playbooks
```

Las pruebas renderizan cada carpeta con `kubectl kustomize` y revisan lo que la Fase 3 cambia: las dos instancias en workers distintos, la réplica síncrona, la versión y los parámetros de la Fase 2, los brokers solo en workers, el realm y los esquemas de la Fase 2, que MLflow no lleve la contraseña en la URI y corra con un proceso, sin el ejecutor de trabajos y con más memoria reservada que la que usa, Pod Security `restricted` y que no haya Secrets en el repositorio. `secretos.sh` se prueba con un kubectl falso: no pasa la contraseña por la línea de comandos y no toca un Secret existente.

Falta el ensayo con un clúster: la instalación completa, la segunda corrida sin cambios y las pruebas de recuperación. Se hacen en GCP (T15).
