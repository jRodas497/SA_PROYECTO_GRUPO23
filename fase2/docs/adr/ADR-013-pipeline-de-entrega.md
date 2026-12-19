# ADR-013: Pipeline de entrega con Jenkins en el clúster

- **Estado:** aceptado (revisado por el equipo el 2026-12-19). Propuesto por Operación (T12) el 2026-12-17. T15 agregó el despliegue y el rollback el 2026-12-18. Se corrió en el clúster de GCP el 2026-12-19: el primer build de `develop` probó la vuelta atrás y el segundo desplegó completo ([documento técnico, sección 8](../README.md#8-entrega-continua-con-jenkins)).
- **Fecha:** 2026-12-17
- **Relacionado:** [ADR-010](ADR-010-topologia-del-cluster-y-servicios-con-estado.md), [`acuerdos-infra.md`](../acuerdos-infra.md) §4 y §12, [`infra/jenkins`](../../infra/jenkins/README.md), [`Jenkinsfile`](../../Jenkinsfile).

## Contexto

El enunciado pide un Jenkinsfile con pruebas, agentes que corren como pods en Kubernetes, una imagen por commit y despliegue con Helm, con rollback. Hay que decidir dónde corren los agentes y con qué se construyen las imágenes. Dos restricciones lo condicionan:

- **47 de las 135 clases de prueba de Java usan Testcontainers**, entre ellas las de concurrencia y sobreventa contra PostgreSQL real. Las pruebas de Pagos en Go también levantan PostgreSQL, Kafka y Schema Registry. Todas necesitan un Docker. Un pod agente no lo trae.
- **El namespace `plataforma` aplica el nivel `baseline` de Pod Security**, que prohíbe contenedores privilegiados y perfiles `seccomp` o AppArmor `Unconfined`.

| Opción para construir y probar | Dentro de `baseline` | Pruebas con Docker | Dockerfiles actuales |
|---|---|---|---|
| Docker dentro del pod (dind), privilegiado | No | Todas | Sí: es BuildKit, igual que en local |
| BuildKit sin root | No: pide `seccomp` y AppArmor `Unconfined` | No | Sí |
| Kaniko (el original se archivó en 2025; siguen *forks*) | Sí: corre como root, sin privilegios | No | Hay que comprobar `RUN --mount=type=cache` y el `.dockerignore` por Dockerfile |
| Agente sin Docker | Sí | Se saltan 47 clases (tienen `disabledWithoutDocker`) | — |

## Decisión

**Las pruebas y las imágenes corren en un namespace propio, `ci`, privilegiado y aislado, con Docker dentro del pod.** El controller de Jenkins y el despliegue se quedan en `plataforma`, sin privilegios.

| Pieza | Dónde | Cómo |
|---|---|---|
| Controller | `plataforma`, en el nodo de datos | Chart oficial `jenkins` 5.15.18, configurado como código (JCasC): credenciales desde Secrets y el trabajo multibranch. Su volumen es `local-path`, así que va al nodo que no se drena |
| Agente de pruebas e imágenes | `ci`, en el nodo de datos | Pod por build con `jnlp`, `java`, `go`, `helm` y `dind` ([`agente-ci.yaml`](../../infra/jenkins/agente-ci.yaml)) |
| Agente de despliegue (T15) | `plataforma` | Pod sin privilegios con la ServiceAccount `jenkins` ([`agente-despliegue.yaml`](../../infra/jenkins/agente-despliegue.yaml)), con `helm` y `grpcurl` |
| Registro | `ghcr.io/isaacloarca` | Repositorios `ticketera-monolito`, `-inventario` y `-pagos`. Etiqueta: `git rev-parse --short=12 HEAD`. Se publica solo desde `develop` y `main`; las demás ramas construyen sin publicar |

**Etapas del Jenkinsfile:** versión (la etiqueta) → pruebas en paralelo (Maven `verify`, `go vet` y `go test -race`, `helm lint --strict` y `helm template` de los cuatro charts) → imágenes → despliegue y prueba de humo, solo en `develop`. Si una prueba falla, no hay imagen; si el despliegue o el humo fallan, hay rollback.

**Despliegue (T15).** [`desplegar.sh`](../../infra/jenkins/desplegar.sh) actualiza Pagos, Inventario, el monolito y la fachada, en ese orden:

- **Conserva los cortes.** Los destinos `grpc` e `inventario` viven en los `--set` de cada release. Un `helm upgrade` normal los devolvería a los valores del chart y el monolito volvería a escribir en las bases viejas. `--reset-then-reuse-values` los mantiene y toma los valores nuevos del chart.
- **Solo actualiza releases que existen.** La primera instalación depende del corte de cada servicio y es manual.
- **Todo o nada.** Guarda la revisión de cada release antes de tocarlo. Si uno no queda listo o falla el humo, todos vuelven a la suya.
- **El rollback no revierte la base.** Una migración tiene que servirle también a la versión anterior.

**Cómo se compensa el privilegio de `ci`:**

- Los agentes no tienen token de Kubernetes (`automountServiceAccountToken: false`) ni permisos.
- NetworkPolicy: nadie entra. Solo salen al DNS, al controller por el puerto 8080 (WebSocket) e internet. No llegan a pods, Services, nodos ni al servidor de metadatos.
- El demonio de Docker escucha solo en `127.0.0.1` dentro del pod.
- Cuota de un pod a la vez, y el pod se borra al terminar el build.
- Solo se construyen ramas del repositorio del equipo, no *forks*. Quien puede empujar una rama ya es administrador del clúster: el agente no le da nada que no tenga.

**Caché.** Un volumen de 20 GiB guarda las imágenes y capas de Docker, el repositorio de Maven y los módulos de Go. Sin él, cada build descarga unas 8 imágenes de Docker Hub, que limita las descargas anónimas por IP. Como es `ReadWriteOnce`, el Jenkinsfile toma el candado `agente-ci` antes de pedir el pod, y la cuota impide un segundo pod.

## Alternativas descartadas

- **Agentes en `plataforma` con Kaniko:** las pruebas de sobreventa no correrían en el pipeline, que es lo que más importa comprobar. Además falta probar si el *fork* soporta los Dockerfiles como están.
- **Cambiar `plataforma` a `privileged`:** el privilegio quedaría junto a Keycloak, la fachada y los secretos de Jenkins.
- **Jenkins fuera del clúster:** el enunciado pide agentes en Kubernetes, y el despliegue necesitaría credenciales del clúster fuera de él.
- **GitHub Actions:** el enunciado pide Jenkins.
- **Webhook de GitHub:** el controller no tiene URL pública. Jenkins revisa el repositorio cada 5 minutos.

## Consecuencias

- El nodo de datos lleva además el controller (0.25 CPU y 1 GiB pedidos) y, mientras hay un build, el agente (1.65 CPU y 4.8 GiB). Según `acuerdos-infra.md` §1.1 ese nodo tiene 3.9 CPU asignables y 1.8 pedidos, así que entra con poco margen. Si se queda `Pending`, se bajan los pedidos de `java` o se mueve el agente a un worker, lo que obliga a mover la caché.
- Un build espera a otro, incluso de otra rama. Para tres integrantes alcanza.
- dind usa MTU 1400, menor que la de la red de pods. Con 1500, las descargas grandes se quedan colgadas.
- Las credenciales (lectura de GitHub, porque el repositorio es privado, y publicación en el registro) viven en Secrets de `plataforma` y entran a Jenkins por JCasC. El token del registro debe ser de la cuenta dueña de `ghcr.io/isaacloarca`.
