# Jenkins

Entrega continua de la fase 2: por cada commit corre las pruebas, revisa los charts y construye las imágenes; en `develop` y `main` además las publica con el SHA corto del commit, y en `develop` las despliega. Las decisiones están en el [ADR-013](../../docs/adr/ADR-013-pipeline-de-entrega.md) y las etapas, en el [`Jenkinsfile`](../../Jenkinsfile).

| Archivo | Qué hace |
|---|---|
| `instalar.sh` | aplica `ci.yaml`, crea los Secrets e instala el chart oficial de Jenkins |
| `valores.yaml` | valores del chart: controller en el nodo de datos, credenciales y trabajo multibranch como código (JCasC) |
| `ci.yaml` | namespace `ci` de los agentes: permisos, caché, cuota y NetworkPolicy |
| `agente-ci.yaml` | el pod de cada build: `jnlp`, `java`, `go`, `helm` y `dind` |
| `revisar-charts.sh` | `helm lint --strict` y `helm template` de los cuatro charts |
| `construir-imagenes.sh` | construye las tres imágenes y, en `develop` y `main`, las publica |
| `agente-despliegue.yaml` | el pod del despliegue, en `plataforma`: `jnlp`, `helm` y `grpcurl` |
| `desplegar.sh` | `subir` actualiza los cuatro releases con la etiqueta; `volver` los devuelve a su revisión anterior |
| `humo.sh` | comprueba por la fachada la salud del monolito y que Catálogo, Inventario y Órdenes respondan |

## Instalación

Requisitos: la plataforma instalada (`infra/instalar.sh`), `kubectl` con permisos de administrador y Helm 4.

1. En `infra/secretos/secretos.env` (permisos 600, fuera de Git) completar las variables `JENKINS_*` de [`plantilla.env`](../secretos/plantilla.env):
   - `JENKINS_GITHUB_USUARIO` y `JENKINS_GITHUB_TOKEN`: el repositorio es privado. Sirve un token clásico con alcance `repo` de cualquier colaborador.
   - `JENKINS_REGISTRO_USUARIO` y `JENKINS_REGISTRO_TOKEN`: token con `write:packages` **de la cuenta dueña** de `ghcr.io/isaacloarca`. GHCR no acepta tokens de otra cuenta.
2. `infra/jenkins/instalar.sh`. Un Secret existente no se toca; para cambiar credenciales: `infra/jenkins/instalar.sh --rotar`.
3. Entrar: `kubectl -n plataforma port-forward svc/jenkins 8080:8080` y abrir <http://localhost:8080>. El script dice cómo leer la contraseña.

El trabajo `ticketera` ya existe: revisa el repositorio cada 5 minutos y corre **solo `develop` y `main`**, que son las ramas que publican imágenes y despliegan (filtro `headWildcardFilter` en `valores.yaml`). Sin ese filtro, el primer escaneo encolaba todas las ramas con `fase2/Jenkinsfile`, las volvía a encolar en cada escaneo mientras no tuvieran un build, y `develop` esperaba horas por el único agente. Para no esperar: *Scan Multibranch Pipeline Now*.

Si los paquetes de GHCR quedan privados, el clúster necesita el Secret `registro-imagenes` para descargarlos (`REGISTRO_USUARIO` y `REGISTRO_TOKEN` en `crear-secretos.sh`). También se pueden hacer públicos desde GitHub.

## Despliegue

Cada build de `develop` despliega, hace la prueba de humo y, si algo falla, vuelve atrás solo. Antes del primero:

1. Instalar los cuatro releases a mano (`desplegar.sh` no los crea).
2. Aplicar los permisos: `kubectl apply -f infra/k8s/rbac-jenkins.yaml`. Sin `batch/jobs`, Inventario falla en su hook `migrar`.

Durante un corte de datos o la venta flash oficial, deshabilitar el trabajo en Jenkins: un despliegue reinicia los pods.

## Problemas típicos

| Síntoma | Causa probable | Qué revisar |
|---|---|---|
| El build espera con «Waiting for lock agente-ci» | Otro build, quizá de otra rama, tiene el agente | Es lo esperado: un agente a la vez, por la caché |
| El pod de agente no aparece o queda `Pending` | Cuota de `ci`, falta de CPU en el nodo de datos o el volumen atado a otro nodo | `kubectl -n ci describe pod -l app.kubernetes.io/name=agente-ci` y `kubectl -n ci describe quota` |
| `violates PodSecurity` al crear el pod | El namespace `ci` no tiene `enforce: privileged` | `kubectl get ns ci --show-labels`; volver a aplicar `ci.yaml` |
| Las pruebas con Testcontainers fallan con `Could not find a valid Docker environment` | `dind` todavía no arrancó o se reinició | `kubectl -n ci logs <pod> -c dind` |
| Descargas que se quedan colgadas dentro de `dind` | MTU mayor que la de la red de pods | `agente-ci.yaml` usa 1400; comparar con `ip link` en un pod de la aplicación |
| `toomanyrequests` de Docker Hub | Límite de descargas anónimas por IP | La caché evita repetir descargas; si se borró, esperar o iniciar sesión en Docker Hub dentro de `dind` |
| `denied` o `unauthorized` al publicar | El token no es de la cuenta dueña del registro o no tiene `write:packages` | Rotar `JENKINS_REGISTRO_*` y `instalar.sh --rotar` |
| `<release> no está instalado` | Falta la primera instalación | `helm list -A` |
| `jobs.batch is forbidden` | RBAC sin actualizar | Volver a aplicar `rbac-jenkins.yaml` |
| `another operation (install/upgrade/rollback) is in progress` | Un build se cortó a medias | `helm -n <ns> history <release>` y `helm rollback` a la última revisión `deployed` |
| El escaneo no encuentra ramas | Token de GitHub sin acceso al repositorio | *Scan Multibranch Pipeline Log* del trabajo |
