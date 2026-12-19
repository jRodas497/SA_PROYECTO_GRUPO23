# Infraestructura

`infra/` tiene dos generaciones. Las carpetas de la Fase 1 siguen sirviendo para desarrollar con Docker Compose; las de la Fase 2 son las del clúster kubeadm que se califica.

| Carpeta | Fase | Contenido | Tarea |
|---|---|---|---|
| `postgres/`, `kafka/`, `schema-registry/` | 1 (Compose) | Scripts de inicio de Compose. `kafka/topicos.txt` y `schema-registry/registrar_esquemas.py` también los usa la Fase 2 | — |
| [`kubeadm/`](kubeadm/README.md) | 2 | Preparación de nodos, `kubeadm init`, Calico, complementos y verificación del clúster | T18 |
| `k8s/` | 2 | Namespaces por capa, RBAC de los agentes de Jenkins, ConfigMaps de direcciones | T17, T18 |
| `secretos/` | 2 | Creación de Secrets sin valores en Git (`plantilla.env` → `secretos.env`, fuera de Git) | T17, T19 |
| `datos/` | 2 | PostgreSQL y Redis (StatefulSets), bases y roles por servicio, corte y rollback de permisos (`postgres/corte/corte.sh`), consola y procedimiento del corte de Inventario (`postgres/corte/README.md`) | T19 |
| `strimzi/` | 2 | Operador Strimzi 1.4.0, Kafka KRaft (KafkaNodePool), KafkaTopic de la Fase 1 | T20 |
| `plataforma/` | 2 | Schema Registry, registro de esquemas Avro, Keycloak con el realm de la Fase 1 | T21 |
| `observabilidad/` | 2 | Prometheus, Grafana, kube-state-metrics, node-exporter, PodMonitor de Kafka y dashboards de negocio y técnico (`dashboards/`) | T23, T14 |
| `instalar.sh` | 2 | Instala todo lo anterior en orden (idempotente) | — |
| `verificar-plataforma.sh` | 2 | Verifica lo instalado y guarda la evidencia | — |

Los charts de los servicios y de la fachada están en [`../charts`](../charts) y el contrato completo (nombres, puertos, Secrets, métricas) en [`../docs/acuerdos-infra.md`](../docs/acuerdos-infra.md).

## Pruebas sin clúster

| Comando | Qué prueba |
|---|---|
| `pruebas/plataforma/validar_manifiestos.sh` | Lint y render de charts, reglas del enunciado sobre lo renderizado, kubeconform contra Kubernetes 1.36 y los CRD de Strimzi 1.4.0, configuración de Envoy, shellcheck |
| `pruebas/plataforma/probar_fachada.sh` | Ruteo por método, corte y rollback, métodos no publicados y backpressure con Envoy real y backends simulados |
| `pruebas/plataforma/probar_bases.sh` | Bases y roles por servicio con PostgreSQL 18.7 real y las migraciones de la Fase 1; corte y rollback de permisos; rotación |
| `pruebas/plataforma/probar_secretos.sh` | Coherencia, idempotencia y rotación de Secrets; ningún valor en la consola ni en argumentos |

## Pruebas en el clúster

| Comando | Qué prueba |
|---|---|
| `infra/kubeadm/verificar-cluster.sh` | Nodos, CNI, DNS, PVC, red entre nodos, NetworkPolicy y metrics-server |
| `infra/verificar-plataforma.sh` | Aislamiento de bases, Redis, Kafka (brokers por nodo, ISR), esquemas, JWKS, réplicas y métricas |
| `pruebas/drain/drenar_worker.sh <worker>` | Venta durante el drain de un worker, con la carga de T13 y la auditoría de T07 |
