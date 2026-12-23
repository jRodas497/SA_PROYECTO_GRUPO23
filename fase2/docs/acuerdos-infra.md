# Acuerdos de infraestructura (Fase 2)

- **Estado:** propuesta de Plataforma (Integrante 3, T17) para el acuerdo H0 del 15/12. Aplicación (Integrante 1) y Operación (Integrante 2) la revisan en el PR; lo que no se objete queda congelado para H1.
- **Base:** `fase2/` copiada de `v1.0.0` (`c298f91`), con el contrato de Pagos de `docs/contratos/pagos.md` (T09).
- **Regla de cambio:** nombres, puertos, claves de Secrets y nombres de métricas no se cambian sin avisar en el canal del equipo y actualizar este archivo en el mismo PR.

## 1. Clúster

| Tema | Acuerdo |
|---|---|
| Instalación | kubeadm, un nodo de control y dos workers creados a mano (sin Terraform, sin kind, minikube ni K3s). Detalle en [`infra/kubeadm/README.md`](../infra/kubeadm/README.md) |
| Versión | Kubernetes v1.36.8, containerd del sistema operativo con `SystemdCgroup = true` |
| CNI | Calico v3.33.1 (operador) con VXLAN; soporta NetworkPolicy, necesario para la decisión D3 de Pagos |
| DNS | CoreDNS de kubeadm, dominio `cluster.local` |
| Almacenamiento | `local-path` v0.0.39 como StorageClass por defecto (`WaitForFirstConsumer`). Un PVC queda atado al nodo donde se creó: ver §6 |
| Métricas para HPA | metrics-server v0.9.1 |
| Nodos propuestos | 3 VMs Ubuntu 24.04 con 50 GB de disco. Prueba gratuita de GCP (tope de 8 vCPU a la vez): control `e2-standard-4` (4 vCPU, 16 GB), que además aloja la capa de datos, un broker de Kafka y Prometheus; dos workers `e2-standard-2` (2 vCPU, 8 GB) para las aplicaciones. Presupuesto en §1.1. Pendiente de confirmar quién crea las VMs y en qué cuenta |

### 1.1 Capacidad (requests mínimos, a confirmar con `kubectl describe nodes` en el clúster real)

| Nodo | Asignable aprox. | Requests de CPU con las réplicas mínimas |
|---|---|---|
| Control (4 vCPU) | 3.9 CPU, 14.5 GiB | plano de control 0.65, Calico 0.1, PostgreSQL 0.25, Redis 0.1, broker 0.25, operador Strimzi y topic operator 0.25, Prometheus 0.2: **≈ 1.8 CPU** |
| Cada worker (2 vCPU) | 1.9 CPU, 6.5 GiB | monolito 0.25, inventario 0.25, pagos 0.05, fachada 0.1, Keycloak 0.1, Schema Registry 0.1, broker 0.25, Calico y node-exporter 0.12, Grafana o kube-state-metrics 0.1: **≈ 1.3 CPU** |

Consecuencia que hay que conocer: **durante el drain de un worker, el que queda no tiene CPU para recibir todas las réplicas desalojadas**. Cada servicio sigue con al menos una réplica lista (PDB `minAvailable: 1`) y sigue vendiendo, pero algunas réplicas quedan `Pending` y el HPA no puede crecer hasta el `uncordon`. Si la cuota lo permite, un tercer worker resuelve ambas cosas sin cambiar ningún manifiesto.

## 2. Namespaces (uno por capa)

| Namespace | Contenido |
|---|---|
| `aplicacion` | `monolito`, `inventario`, `pagos` |
| `datos` | PostgreSQL y Redis (StatefulSets) |
| `plataforma` | Strimzi y Kafka, Schema Registry, Keycloak, fachada Envoy, controller de Jenkins y sus agentes de despliegue |
| `ci` | Agentes de Jenkins que prueban y construyen imágenes: privilegiado y aislado ([ADR-013](adr/ADR-013-pipeline-de-entrega.md)) |
| `observabilidad` | Prometheus, Grafana, kube-state-metrics, node-exporter |

Cada namespace lleva la etiqueta `ticketera.io/capa=<nombre>`.

## 3. Nombres, DNS y puertos

| Componente | Service (DNS interno) | Puertos | Expuesto fuera del clúster |
|---|---|---|---|
| Fachada (Envoy) | `fachada.plataforma.svc.cluster.local` | gRPC 8080, métricas 9902 | NodePort **30090** (gRPC). Es el único punto de entrada de los clientes |
| Monolito | `monolito.aplicacion.svc.cluster.local` | gRPC 9090, métricas 8081 | No |
| Inventario | `inventario.aplicacion.svc.cluster.local` | gRPC público 9090 (con JWT; solo la fachada), gRPC interno 9091 (`InventarioInternoService`, sin JWT; solo el monolito), métricas 8081 | No |
| Pagos | `pagos.aplicacion.svc.cluster.local` | gRPC 9090, métricas 8081 | No (contrato de Pagos §2) |
| PostgreSQL | `postgres.datos.svc.cluster.local` | 5432 | No |
| Redis | `redis.datos.svc.cluster.local` | 6379 | No |
| Kafka | `ticketera-kafka-bootstrap.plataforma.svc.cluster.local` | 9092 (sin TLS, interno) | No |
| Schema Registry | `schema-registry.plataforma.svc.cluster.local` | 8081 | No |
| Keycloak | `keycloak.plataforma.svc.cluster.local` | 8080 (HTTP), 9000 (salud) | NodePort **30180**, porque los clientes piden tokens y el emisor (`iss`) debe ser una URL pública fija |
| Grafana / Prometheus | `monitoreo-grafana` / `monitoreo-kube-prometheus-prometheus` en `observabilidad` | 80 / 9090 | No: `kubectl port-forward` |

Además de su Service `ClusterIP`, cada servicio gRPC tiene un Service *headless* `<nombre>-pods` (por ejemplo `monolito-pods.aplicacion.svc.cluster.local`). **Todo cliente gRPC interno debe usar el headless con balanceo `round_robin`** (el monolito usa `dns:///inventario-pods.aplicacion.svc.cluster.local:9091` hacia el puerto interno de Inventario; grpc-go usa la misma forma). Con el `ClusterIP`, HTTP/2 mantiene una sola conexión y todas las llamadas caen en el mismo pod: las réplicas nuevas del HPA no recibirían tráfico. La fachada ya resuelve el headless.

## 4. Imágenes

| Tema | Acuerdo |
|---|---|
| Registro | GitHub Container Registry, `ghcr.io/isaacloarca/<repositorio>` (confirmado en T12, ADR-013). Jenkins publica desde `develop` y `main` con un token de esa cuenta |
| Repositorios | `ticketera-monolito`, `ticketera-inventario`, `ticketera-pagos` |
| Tag | SHA corto del commit, 12 caracteres (`git rev-parse --short=12 HEAD`). Nunca `latest` en el clúster |
| Credencial de descarga | Secret `registro-imagenes` (tipo `kubernetes.io/dockerconfigjson`) en `aplicacion`, creado con `infra/secretos/crear-secretos.sh`. Si el paquete es público no hace falta |
| Base | Sin shell y sin root: `gcr.io/distroless/java21-debian12:nonroot` (Java) y `gcr.io/distroless/static-debian12:nonroot` (Go). Usuario 65532 |
| Sistema de archivos | El chart monta la raíz en solo lectura y un `emptyDir` en `/tmp`. Si un servicio necesita escribir en otra ruta, se agrega en sus values |

## 5. Contrato de los charts

Hay una librería común, [`charts/ticketera-lib`](../charts/ticketera-lib), y un chart por servicio (`charts/monolito`, `charts/inventario`, `charts/pagos`, `charts/fachada`) que solo la incluye y fija sus valores. Cada chart se instala como su propio release, para desplegar y hacer `helm rollback` de un servicio sin tocar los otros:

```bash
helm dependency build charts/pagos
helm upgrade --install pagos charts/pagos -n aplicacion --set imagen.tag=<sha12> --wait --timeout 5m
helm rollback pagos 0 -n aplicacion --wait   # 0 = versión anterior
```

| Release | Namespace | Dueño de los values |
|---|---|---|
| `monolito` | `aplicacion` | Aplicación (T06); Plataforma dejó el esqueleto |
| `inventario` | `aplicacion` | Aplicación (T06); Plataforma dejó el esqueleto |
| `pagos` | `aplicacion` | Operación (T11); Plataforma dejó el esqueleto con lo del contrato §10 |
| `fachada` | `plataforma` | Plataforma (T22) |

Lo que la librería ya resuelve y no hay que repetir: Deployment con `RollingUpdate` (`maxUnavailable: 0`), sondas gRPC *startup*, *liveness* y *readiness*, requests y limits, `PodDisruptionBudget` (`minAvailable: 1`), antiafinidad **preferida** por nodo más `topologySpreadConstraints` con `ScheduleAnyway`, HPA por CPU, Service `ClusterIP` + headless, `ServiceMonitor`, `NetworkPolicy` opcional, contexto de seguridad (no root, sin capacidades, `seccomp RuntimeDefault`, raíz de solo lectura) y una pausa `preStop` para que el pod salga de los endpoints antes de cerrar.

La antiafinidad es preferida y no obligatoria a propósito: con dos workers, una regla obligatoria dejaría la réplica desalojada en `Pending` durante un drain. Con la preferida, las dos réplicas conviven en el worker que queda y el PDB evita que el drain las saque a la vez.

### Values que cada dueño debe revisar

| Clave | Para qué |
|---|---|
| `imagen.repositorio`, `imagen.tag` | Imagen; Jenkins pasa `--set imagen.tag=<sha12>` |
| `salud.servicioLiveness`, `salud.servicioReadiness` | Nombre del servicio en `grpc.health.v1`. Monolito e Inventario (Spring): `liveness` y `readiness`. Pagos (Go): `""` y `ticketera.v1.PagosService` |
| `salud.startup.fallas` × `salud.startup.periodo` | Tiempo máximo de arranque. Java: 36 × 5 s = 180 s. Go: 12 × 5 s |
| `metricas.ruta` | `/actuator/prometheus` (Spring) o `/metrics` (Go) |
| `recursos` | requests y limits; el HPA mide contra el request de CPU |
| `autoescalado` | mínimo 2, máximo y CPU objetivo |
| `entorno` | Variables literales (van a un ConfigMap propio del release) |
| `secretos` | Variables tomadas de un Secret: `{variable, secreto, clave}` |
| `puertosAdicionales` | Otro puerto gRPC con sus propios orígenes en la NetworkPolicy (Inventario: `grpc-interno` 9091, solo el monolito) |
| `trabajos` | Jobs con la misma imagen como hooks de Helm (Inventario: `migrar` en `pre-install,pre-upgrade` y `sembrar`, apagado, en `post-install,post-upgrade`) |
| `segundosListo` | Opcional. Segundos que un pod nuevo lleva listo antes de retirar uno viejo (`minReadySeconds`). Pagos usa 30: sus clientes consultan el DNS del Service headless cada 30 s y, sin la espera, se quedaban solo con direcciones de pods retirados |
| `replicas` | Con `autoescalado.habilitado=false`, `replicas: 0` deja el servicio instalado sin réplicas (antes de su corte) |

**Lo que existe antes de instalar un chart.** La base del servicio, su esquema y su usuario los crea `infra/datos/postgres/crear-bases.sh`; el Secret `<servicio>-bd`, `infra/secretos/crear-secretos.sh`; y el ConfigMap `plataforma-direcciones`, `infra/k8s/direcciones.sh`. Todo eso se crea en la instalación de la plataforma, así que un hook `pre-install` (por ejemplo `migrar` de Inventario) ya los encuentra. Esto responde el [CONFIRMAR] de la sección 10 del contrato de Inventario.

## 6. Datos y ubicación de los servicios con estado

Resumen del [ADR-010](adr/ADR-010-topologia-del-cluster-y-servicios-con-estado.md):

- **PostgreSQL:** una instancia (StatefulSet `postgres`, PVC de 10 Gi) con **una base y un rol exclusivos por dueño**. Si el tutor exige instancias separadas (INC-04) se despliega una instancia por servicio con los mismos nombres de Secret.

  | Base | Rol (dueño) | Esquemas | Usa |
  |---|---|---|---|
  | `ticketera` | `monolito` | `catalogo`, `ordenes`, `notificaciones`, y `inventario` y `pagos` hasta su corte | Monolito |
  | `inventario` | `inventario` | `inventario` | Servicio de Inventario |
  | `pagos` | `pagos` | `pagos` | Servicio de Pagos |
  | `keycloak` | `keycloak` | `public` | Keycloak |

  `CONNECT` está revocado para `PUBLIC` en las cuatro bases: cada rol solo entra a la suya. El corte de cada servicio quita al rol `monolito` el acceso al esquema copiado con `infra/datos/postgres/corte/corte.sh <esquema> revocar`, y lo devuelve con `restaurar` (rollback). La copia de datos es de T03 (Inventario) y T11 (Pagos). El orden completo del corte de Inventario en el clúster, con la pausa en la fachada, la consola con `psql` 18 y los rollback, está en [infra/datos/postgres/corte/README.md](../infra/datos/postgres/corte/README.md).
- **Redis:** una instancia (StatefulSet `redis`, AOF, PVC de 1 Gi) con contraseña. Solo guarda claves de idempotencia; su pérdida no puede causar un segundo cobro porque la barrera es la base (contrato de Pagos §5).
- **Ubicación:** PostgreSQL y Redis corren en el nodo etiquetado `ticketera.io/datos=si`, que por defecto es el nodo de control (con la tolerancia a su *taint*). Así, drenar cualquiera de los dos workers no toca los datos. **Límite:** si se cae o se drena ese nodo, PostgreSQL y Redis no se mueven (su PVC es local) y la venta se detiene hasta que vuelva. No se afirma HA de datos.
- **Kafka:** tres nodos KRaft con rol doble (controlador y broker), uno por nodo del clúster (antiafinidad obligatoria). Factor de replicación 3 y `min.insync.replicas = 2`: drenar un worker deja dos réplicas en ISR y los productores con `acks=all` siguen escribiendo.

## 7. Secrets (nombres y claves; ningún valor en Git)

Se crean con [`infra/secretos/crear-secretos.sh`](../infra/secretos/crear-secretos.sh), que lee un archivo local fuera de Git o genera contraseñas al azar.

| Namespace | Secret | Claves | Lo usa |
|---|---|---|---|
| `datos` | `postgres-admin` | `usuario`, `contrasena` | StatefulSet de PostgreSQL y el Job que crea bases y roles |
| `datos` | `postgres-roles` | `monolito`, `inventario`, `pagos`, `keycloak` | Job de bases y roles (contraseña de cada rol) |
| `datos` | `redis` | `contrasena` | Redis |
| `aplicacion` | `monolito-bd` | `usuario`, `contrasena` | Monolito |
| `aplicacion` | `inventario-bd` | `usuario`, `contrasena` | Inventario |
| `aplicacion` | `pagos-bd` | `usuario`, `contrasena` | Pagos |
| `aplicacion` | `redis` | `contrasena` | Monolito (y quien use Redis) |
| `aplicacion` | `registro-imagenes` | `.dockerconfigjson` | Descarga de imágenes, opcional |
| `plataforma` | `keycloak-bd` | `usuario`, `contrasena` | Keycloak |
| `plataforma` | `keycloak-admin` | `usuario`, `contrasena` | Cuenta administradora inicial de Keycloak |
| `plataforma` | `keycloak-usuarios-prueba` | `contrasena` | Contraseña de `comprador1`, `organizador1`, `admin1` al importar el realm |
| `plataforma` | `jenkins-admin` | `jenkins-admin-user`, `jenkins-admin-password` | Cuenta administradora de Jenkins |
| `plataforma` | `jenkins-credenciales` | `github-usuario`, `github-token`, `registro-usuario`, `registro-token` | Lectura del repositorio y publicación de imágenes desde Jenkins |
| `observabilidad` | `grafana-admin` | `admin-user`, `admin-password` | Grafana |

## 8. Variables de entorno compartidas

El ConfigMap `plataforma-direcciones` del namespace `aplicacion` trae las direcciones de la plataforma. Los charts lo cargan completo con `envFrom`; los nombres son los mismos que ya lee el monolito de la Fase 1.

| Variable | Valor |
|---|---|
| `POSTGRES_HOST` | `postgres.datos.svc.cluster.local` |
| `POSTGRES_PUERTO` | `5432` |
| `REDIS_HOST` | `redis.datos.svc.cluster.local` |
| `REDIS_PUERTO` | `6379` |
| `TICKETERA_EVENTOS_SERVIDORES` | `ticketera-kafka-bootstrap.plataforma.svc.cluster.local:9092` |
| `TICKETERA_EVENTOS_REGISTRO_URL` | `http://schema-registry.plataforma.svc.cluster.local:8081` |
| `TICKETERA_SEGURIDAD_EMISOR` | `http://<IP pública del nodo>:30180/realms/ticketera` (debe ser idéntico al `KC_HOSTNAME` de Keycloak) |
| `TICKETERA_SEGURIDAD_JWKS_URI` | `http://keycloak.plataforma.svc.cluster.local:8080/realms/ticketera/protocol/openid-connect/certs` |

Cada chart agrega lo suyo: `POSTGRES_BASE`, `POSTGRES_USUARIO` y `POSTGRES_CONTRASENA` (desde `<servicio>-bd`), `SPRING_DATA_REDIS_PASSWORD` (desde `redis`) y las propias del servicio (`PAGOS_MODO`, etc.). Se propone que Pagos lea los mismos nombres `POSTGRES_*` y `TICKETERA_EVENTOS_*`.

## 9. Salud

- `grpc.health.v1.Health` en el mismo puerto 9090, sin token (como en la Fase 1).
- **liveness**: solo dice que el proceso responde. Nunca depende de la base, Kafka ni Redis, para que una caída externa no reinicie todos los pods.
- **readiness**: exige la base del servicio. Si cae, el pod sale de los endpoints (y de la fachada) sin reiniciarse.
- **startup**: el mismo servicio que *liveness*, con margen para el arranque de la JVM.

## 10. Métricas

Se adopta la convención del contrato de Pagos §11, aquí obligatoria para los tres servicios:

| Tema | Acuerdo |
|---|---|
| Exposición | HTTP en el puerto 8081 (`metricas`), formato de texto de Prometheus. Spring: `management.server.port=8081` y `micrometer-registry-prometheus` (T06). Go: `/metrics` |
| Recolección | Un `ServiceMonitor` por release (lo crea la librería), cada 15 s. Prometheus agrega la etiqueta `servicio` desde `app.kubernetes.io/name`, así que el código no necesita ponerla |
| RED gRPC | `grpc_server_handled_total{grpc_service, grpc_method, grpc_code}` (contador) y `grpc_server_handling_seconds_bucket{grpc_service, grpc_method, le}` (histograma) |
| Buckets (segundos) | 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, idénticos en Java y Go |
| Unidades | Segundos y bytes, en el nombre (`_seconds`, `_bytes`); contadores con `_total` |
| Etiquetas permitidas | `servicio`, `resultado`, `topico`, `evento_id` y las RED de arriba. **Prohibidas:** `orden_id`, `reserva_id`, `asiento_id`, `pago_id`, comprador o cualquier id por petición |
| Negocio, fuente única | `ticketera_asientos_vendidos_total` (contador; lo incrementa **solo** quien confirma el asiento: el módulo de Inventario del monolito antes del corte y el servicio después) y `ticketera_asientos_disponibles{evento_id}` (gauge, se agrega con `max`). Ventas por minuto = `sum(rate(ticketera_asientos_vendidos_total[1m])) * 60`. **Estado:** el contador existe en el monolito y en Inventario (PR #23); con `grpc`, el monolito deja de publicarlo. Los gauges `ticketera_asientos_disponibles{evento_id}` y `ticketera_asientos_reservados{evento_id}` los publica **solo el servicio de Inventario** (PR #30), leídos de la base cada 5 s (`TICKETERA_INVENTARIO_METRICAS_ASIENTOS_VIGENCIA`). Antes del corte de Inventario no hay serie de disponibles: un panel de disponibilidad solo tiene datos después del corte |
| Lag de Kafka | `kafka_consumergroup_lag{consumergroup, topic, partition}` lo publica Strimzi (Extra Metrics, pod `ticketera-extra-metrics`, puerto `tcp-prometheus` 9404); los servicios no lo calculan. Vale **`-1`** en las particiones donde el grupo todavía no confirmó ningún offset: al sumar, usar `sum by (consumergroup, topic) (clamp_min(kafka_consumergroup_lag, 0))`, como el dashboard técnico, para que esos `-1` no resten ni escondan un lag real |
| Réplicas | `kube_deployment_status_replicas_available` y `kube_horizontalpodautoscaler_status_current_replicas` (kube-state-metrics) |
| Fachada | `envoy_cluster_upstream_rq_total`, `envoy_cluster_upstream_rq_time_bucket` y `envoy_cluster_upstream_rq_pending_overflow` (rechazos por backpressure) |

Los dashboards (T14) se cargan como ConfigMaps con la etiqueta `grafana_dashboard: "1"` en cualquier namespace.

## 11. Fachada

Envoy decide **por método** a dónde va cada llamada. Los clientes siguen usando los mismos `.proto` y solo cambian la dirección a `<IP del nodo>:30090`.

| Método | Destino inicial | Destino después del corte |
|---|---|---|
| `ticketera.v1.CatalogoService/ListarEventos` | monolito | monolito |
| `ticketera.v1.InventarioService/ObtenerDisponibilidad` | monolito | inventario (T03) |
| `ticketera.v1.InventarioService/ReservarAsiento` | monolito | inventario (T03) |
| `ticketera.v1.OrdenesService/CrearOrden` | monolito | monolito |
| `ticketera.v1.OrdenesService/ConsultarOrden` | monolito | monolito |
| `ticketera.v1.BoletosService/ValidarBoleto` (Fase 3) | monolito | monolito |
| `grpc.health.v1.Health/Check` | monolito | monolito |
| Cualquier otro (incluido `PagosService`) | sin ruta: `UNIMPLEMENTED` | sin ruta |

Desde la Fase 3 la fachada también acepta **gRPC-Web** en el mismo puerto y con las mismas rutas, para el cliente web ([ADR-021](../../fase3/docs/adr/ADR-021-puente-grpc-web.md)).

Además de `monolito` e `inventario`, una ruta acepta el destino reservado **`rechazar`**: Envoy responde `UNAVAILABLE` sin llamar a ningún servicio. Lo usa el corte de Inventario para pausar `ReservarAsiento` mientras se copian los datos (`--set rutas.reservarAsiento.destino=rechazar`). Como la configuración de Envoy es estática, el cambio reinicia los pods de la fachada uno por uno; con `--wait`, el comando termina cuando la pausa ya está en todos.

Cambiar un destino es `helm upgrade fachada ... --set rutas.<clave>.destino=inventario`, y el rollback de ruteo es `helm rollback fachada`. **El rollback de ruteo no revierte datos:** después de que Inventario escribió en su base, volver al monolito exige el procedimiento de datos de T03. El detalle está en el [ADR-011](adr/ADR-011-fachada-envoy-por-metodo.md).

## 12. Jenkins

- El controller y los agentes de despliegue corren en `plataforma` con la ServiceAccount `jenkins` ([`infra/k8s/rbac-jenkins.yaml`](../infra/k8s/rbac-jenkins.yaml)): puede crear pods de agente en `plataforma` y desplegar con Helm en `aplicacion` y la fachada en `plataforma`. No tiene permisos de clúster ni sobre `datos`.
- Las pruebas y las imágenes corren en otros pods, en el namespace `ci` ([`infra/jenkins/ci.yaml`](../infra/jenkins/ci.yaml)). Es privilegiado porque usan Docker dentro del pod (Testcontainers y BuildKit), pero no tienen permisos de Kubernetes ni salida hacia el clúster ([ADR-013](adr/ADR-013-pipeline-de-entrega.md)).
- El controller se instala con [`infra/jenkins/instalar.sh`](../infra/jenkins/README.md), configurado como código; los Secrets `jenkins-admin` y `jenkins-credenciales` salen de las variables `JENKINS_*` de `secretos.env`.

## 13. Numeración de ADR (propuesta)

Para no chocar en paralelo: 007–009 Aplicación (extracción y lenguajes, base por servicio y migración, resiliencia), 010–011 Plataforma (topología y fachada), 012 en adelante Operación (objetivo p95, pipeline).

En `develop` ya están 007–009 y 014 (Aplicación; la resiliencia quedó en 014) y 010–011 (Plataforma). Quedan libres 012 y 013 para Operación; si necesita más, sigue en 015.

## 14. Pendientes y dependencias

| Id | Pendiente | De quién |
|---|---|---|
| P-1 | **Resuelto (2026-12-18).** Proyecto de GCP en `us-central1-a`: `t23-control` (e2-standard-4, IP externa fija) y `t23-worker-1` y `t23-worker-2` (e2-standard-2), con Ubuntu 24.04 y la regla de firewall `t23-k8s-externo` limitada a las IP del equipo. El equipo entra con IAM de mínimo privilegio y OS Login. Clúster y plataforma verificados en PASA (`docs/evidencias/plataforma/`, PR #36), con los cortes de Inventario y Pagos hechos | Equipo; Plataforma instala |
| P-2 | **Resuelto (T12).** `ghcr.io/isaacloarca`; si los paquetes quedan privados, el clúster usa el Secret `registro-imagenes` | Operación (T12) |
| P-3 | **Resuelto (PR #23).** Monolito e Inventario exponen `/actuator/prometheus` en 8081; los charts tienen `metricas.habilitadas: true` | Aplicación (T06) |
| P-4 | **Resuelto (PR #23 y #26).** Con destino `grpc`, el monolito ya no migra ni usa el esquema `inventario` ni el de `pagos` (`ModulosDePersistencia.de`), así que `corte.sh revocar` ya se puede correr después de cambiar el destino | Aplicación (T03, T04) y Operación (T11) |
| P-5 | **Resuelto (PR #20 y #26).** El monolito llama a Inventario y a Pagos con `round_robin` sobre sus Services headless; las direcciones están en el chart del monolito | Aplicación (T04, T05) |
| P-6 | Instancia PostgreSQL compartida con bases separadas (INC-04) | Tutor |
| P-7 | Resuelto sin cambiar el realm: `pruebas/venta-flash/identidades.py` crea 50 compradores con la API de administración y pide sus tokens por PKCE justo antes de la carga. En el clúster usa los Secrets `keycloak-admin` y `keycloak-usuarios-prueba` | Operación (T13) |
| P-8 | **Resuelto (PR #23).** `servicios/inventario/Dockerfile`: `ENTRYPOINT java -jar` sin argumentos fijos, usuario 65532 y `EXPOSE 9090 9091 8081` | Aplicación |
| P-9 | **Resuelto (2026-12-18).** Pagos tiene servidor gRPC, salud, métricas, relay a Kafka y Dockerfile. Su imagen se publica en `ghcr.io/isaacloarca` (P-2), ahora desde Jenkins con la etiqueta del commit, y corre en el clúster de GCP | Operación (T12) |
| P-10 | **Resuelto (PR #30).** Gauge `ticketera_asientos_disponibles{evento_id}` en el servicio de Inventario (sección 10); el monolito no lo publica | Aplicación (T06) con Operación (T14) |
