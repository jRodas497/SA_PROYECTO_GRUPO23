# Pipeline de producción

Jenkins en el clúster de GCP. Con cada commit en `develop` o `main` corre las pruebas y publica las cinco imágenes en Artifact Registry. Solo en `develop` además despliega los seis releases y, si algo falla, vuelve a la revisión anterior. El pipeline está en [`fase3/Jenkinsfile`](../../Jenkinsfile).

| Archivo | Para qué |
|---|---|
| [`instalar.sh`](instalar.sh) | Instala o actualiza Jenkins, el namespace `ci` y el trabajo multibranch. Se puede correr varias veces |
| [`valores.yaml`](valores.yaml) | Valores del chart oficial de Jenkins (5.15.18): controller, JCasC, plantillas de agentes y trabajo |
| [`jenkins.env.ejemplo`](jenkins.env.ejemplo) | Plantilla sin valores del archivo de la instalación |
| [`ci.yaml`](ci.yaml) | Namespace `ci`: permisos, caché, cuota y red del agente |
| [`agente-ci.yaml`](agente-ci.yaml) | Pod de pruebas e imágenes |
| [`imagenes.sh`](imagenes.sh) | Revisa qué imágenes faltan en el registro, las construye y las publica |
| [`desplegar.sh`](desplegar.sh) | Revisa los charts, instala los releases, hace la prueba de humo HTTP y vuelve atrás |
| [`valores/`](valores/) | Valores de producción de cada release |
| [`carpeta-servicios.env`](carpeta-servicios.env) | Único lugar donde se define la carpeta de los servicios (hoy `fase2`) |
| [`probar.sh`](probar.sh) | Pruebas sin nube ni clúster |

De la Fase 2 se usan sin copiarlos: `fase2/infra/k8s/rbac-jenkins.yaml` (cuenta `jenkins` y permisos de Helm), `fase2/infra/jenkins/agente-despliegue.yaml` (pod de despliegue) y `fase2/infra/jenkins/humo.sh` (prueba gRPC por la fachada).

## Cómo funciona

1. **Versión.** La etiqueta es el SHA del commit, 12 caracteres.
2. **Pruebas**, en paralelo: Maven en `fase2/` (monolito e Inventario, con Testcontainers), Go en Pagos, lint y render de los seis charts con los valores de producción, y las pruebas de estos scripts y de `fase3/infra/registro`. Las pruebas del detector y del cliente web corren dentro de sus Dockerfiles: si una falla, no hay imagen.
3. **Imágenes.** Las etiquetas del registro no se pueden reescribir. Por eso:
   - `revisar`, en el contenedor `go`, pide un token y le pregunta a la API de Artifact Registry por cada etiqueta. Con 200 la imagen se salta y con 404 se construye. Cualquier otra respuesta (401, 403, 5xx o ninguna) hace fallar el build: un error de red no se toma como "no existe".
   - `construir`, en `dind`, construye solo las que faltan.
   - `token` pide un token nuevo de 30 minutos justo antes de publicar y lo deja en un volumen en memoria.
   - `publicar` hace `docker login` con ese token por la entrada estándar, lo borra y sube las imágenes.

   En una rama que no es `develop` ni `main` se construye todo sin publicar.
4. **Despliegue**, solo en `develop`, en un pod de `plataforma` sin privilegios:
   - `helm upgrade --install` de `pagos`, `inventario`, `monolito`, `fachada`, `cliente-web` y `detector`, en ese orden, con `--wait`.
   - Después corren la prueba gRPC de la fachada y la HTTP del cliente web y del detector.
   - Si algo falla, cada release tocado vuelve en orden inverso a la revisión que tenía desplegada antes del build.
   - Un release que se instalaba por primera vez no tiene a dónde volver: queda instalado como quedó, no se desinstala y el build falla.

Un build a la vez: `lock('ticketera-entrega')` vale para todas las ramas, y la cuota de `ci` solo deja un pod. Plazos: 75 minutos por etapa, 150 en total, y 10 minutos por release.

## Instalación

Antes de empezar hace falta:

- El clúster con los namespaces de la Fase 2, que crea el playbook `sitio.yml`.
- Las dependencias, que crea `dependencias.yml`: Secrets de las bases y ConfigMap `plataforma-direcciones`.
- El plugin de credenciales del kubelet, que instala `registro.yml`.
- La segunda pasada de Terraform con `jwks_cluster`. Sin ella no existe el proveedor de identidad y STS rechaza el token.
- `kubectl` con permisos de administrador y Helm 4, en el nodo de control.

```bash
cp fase3/infra/jenkins/jenkins.env.ejemplo fase3/infra/jenkins/jenkins.env   # Git lo ignora
# completar REGISTRO_IMAGENES, CUENTA_SERVICIO y AUDIENCIA con:
#   terraform output -raw repositorio_imagenes / cuenta_jenkins / audiencia_jenkins
# REPOSITORIO_GIT y JENKINS_GITHUB_* con el repositorio y un token de solo lectura
# y JENKINS_ADMIN_CONTRASENA con la contraseña del administrador (obligatoria)
fase3/infra/jenkins/instalar.sh
```

Primero el script revisa que estén todas las variables obligatorias, la contraseña del administrador incluida, y que tengan la forma esperada. Si falta una, corta sin tocar el clúster y sin mostrar valores. La contraseña no se genera: es la del archivo.

Después aplica estas cosas en orden:

1. El RBAC de la Fase 2.
2. `ci.yaml`.
3. Los Secrets `jenkins-admin` y `jenkins-credenciales` (sin `--rotar`, un Secret que ya existe se conserva).
4. El chart. Le pasa los datos de la instalación en un archivo temporal y el contenido de los dos pods de agente con `--set-file`. La audiencia reemplaza `__AUDIENCIA__` en el token proyectado del agente de CI.

Ni el proyecto ni la audiencia quedan escritos en el repositorio. Para entrar:

```bash
kubectl -n plataforma port-forward svc/jenkins 8080:8080
kubectl -n plataforma get secret jenkins-admin -o jsonpath='{.data.jenkins-admin-password}' | base64 -d
```

Jenkins no es público, así que GitHub no puede avisarle de un push. Jenkins revisa las ramas cada 5 minutos. Para no esperar, se usa "Scan Multibranch Pipeline Now".

**Cuándo volver a correr `instalar.sh`.** Al cambiar `valores.yaml`, `agente-ci.yaml`, `fase2/infra/jenkins/agente-despliegue.yaml`, la audiencia o la cuenta. Las plantillas de los agentes viven en el JCasC del controller: un cambio en la rama no llega a Jenkins hasta reinstalar. Para cambiar las credenciales se usa `instalar.sh --rotar`, que reinicia el controller.

## Uso

- **Desplegar:** un merge a `develop`. Las imágenes de `main` se publican pero no se despliegan.
- **Repetir un build:** "Build Now" en la rama. Las imágenes ya publicadas se saltan; si no falta ninguna, tampoco se pide token.
- **Volver atrás a mano:** `helm -n <ns> history <release>` y `helm -n <ns> rollback <release> <revisión> --wait`, en el orden inverso al de instalación.
- **Probar los scripts:** `fase3/infra/jenkins/probar.sh` necesita Python 3, y shellcheck si está instalado. No usa la nube, un clúster ni Docker.
- **Cambiar un valor de producción:** se edita `valores/<release>.yaml`. El pipeline instala con `-f`, así que un `--set` que alguien haya puesto a mano en el clúster se pierde en el siguiente despliegue.

## Fallas

| Síntoma | Cómo confirmarlo | Cómo corregirlo | Cuándo se nota |
|---|---|---|---|
| `instalar.sh` termina con "Falta JENKINS_ADMIN_CONTRASENA" o "no tiene la forma esperada" | El mensaje nombra la variable; no muestra su valor | Completar la variable en `jenkins.env` (sin espacios) y repetir. No se aplicó nada en el clúster | Al instante |
| Un push no arranca ningún build | "Scan Multibranch Pipeline Log" del trabajo `ticketera` | Revisar `REPOSITORIO_GIT`, el token de GitHub (`instalar.sh --rotar`) y la salida del controller a internet | Hasta 5 minutos, el intervalo de revisión |
| El build queda en "Waiting for lock ticketera-entrega" | Página "Lockable Resources" | Esperar al build de la otra rama o abortarlo | En cuanto arranca |
| El pod de CI queda `Pending` | `kubectl -n ci describe pod -l app.kubernetes.io/name=agente-ci`: `exceeded quota`, `Insufficient cpu` o el PVC atado a otro nodo | Liberar CPU en los workers. Si el nodo del PVC `cache-agente` está lleno, borrar el PVC (se pierde solo la caché) | 5 minutos (`slaveConnectTimeoutStr`); después el build falla |
| `revisar` termina con "sin respuesta" | `kubectl -n ci exec <pod> -c go -- curl -sS -o /dev/null -w '%{http_code}' https://artifactregistry.googleapis.com/` | Revisar Cloud NAT, DNS y la NetworkPolicy `agentes`. La salida a Google y GitHub va por `0.0.0.0/0` | 20 s por consulta |
| "STS no devolvió un token federado" | Ver `aud` y `sub` sin mostrar la firma: `kubectl -n ci exec <pod> -c go -- sh -c 'cut -d. -f2 /var/run/secrets/gcp/token \| base64 -d'` | `AUDIENCIA` mal copiada (reinstalar), falta el `jwks_cluster` de Terraform, o el pod no corre como `ci/agente` | Primera consulta de `revisar` |
| "IAM Credentials no devolvió un token" | Mensaje de `token-registro.sh` | Falta `roles/iam.workloadIdentityUser` del pool sobre `t23-jenkins` (Terraform) | Primera consulta de `revisar` |
| `revisar` termina con "sin permiso" | Mismo mensaje, con 401 o 403 | Falta `artifactregistry.writer` sobre el repositorio, o `REGISTRO_IMAGENES` apunta a otro proyecto | Primera consulta |
| `revisar` dice "no existe (revisar REGISTRO_IMAGENES)" | `terraform output repositorio_imagenes` | Corregir `jenkins.env` y reinstalar | Primera consulta |
| `docker push` rechazado porque la etiqueta ya existe | Mensaje de `publicar` | Alguien publicó la misma etiqueta entre `revisar` y `publicar`. Repetir el build: `revisar` la salta | Al publicar |
| `toomanyrequests` al construir | Log de `construir` | Límite de Docker Hub para las imágenes base: esperar y repetir | Al construir |
| Maven falla con "Could not find a valid Docker environment" o se cuelga descargando | Log de la etapa Java. `kubectl -n ci logs <pod> -c dind` | `dockerd` no arrancó. Los cuelgues suelen ser de MTU: ya va en 1400 | En la etapa de pruebas |
| `helm` falla con `forbidden` | El mensaje nombra el recurso y el namespace | Aplicar `fase2/infra/k8s/rbac-jenkins.yaml` (lo hace `instalar.sh`). Un tipo de recurso nuevo en un chart necesita su regla | En el release que lo usa |
| "another operation (install/upgrade/rollback) is in progress" | `helm -n <ns> history <release>`: la última revisión está en `pending-*` | Pasa si un build se abortó a mitad de un release. `helm -n <ns> rollback <release> <última deployed>` y repetir el build | En el siguiente build |
| Un release no queda listo (`ImagePullBackOff`, `CrashLoopBackOff`) | `kubectl -n <ns> get pods` y `describe pod` | Imagen: revisar el plugin de credenciales del kubelet (`registro.yml`). Arranque: Secrets y `plataforma-direcciones` de `dependencias.yml`. El pipeline vuelve atrás solo | Hasta 10 minutos por release (`--timeout`) |
| Falla la prueba de humo | Log de la etapa: qué comprobación falló y tras cuántos intentos | Fachada: `fase2/infra/jenkins/humo.sh` necesita el monolito sano y la validación de JWT. HTTP: el Service del cliente web o la readiness del detector. El pipeline vuelve atrás solo | Un minuto de reintentos |
| La vuelta atrás dice "primera instalación" | Log de `volver` y `helm -n <ns> history <release>`: solo hay revisiones `failed` | Corregir y repetir el build: `upgrade --install` actualiza un release fallido. Si se quiere limpiar, `helm uninstall` solo en releases sin datos (fachada, cliente web, detector) | Al terminar el build |
| "FALLA la vuelta atrás de ..." | `helm -n <ns> history <release>` | Volver a mano con `helm rollback` y revisar los pods | Al terminar el build |
| El detector está listo pero `ticketera_anomalia_puntaje` queda en NaN | `/metrics` del detector y `ticketera_anomalia_ultima_consulta_segundos` | Falta Prometheus `monitoreo` en `observabilidad` o tráfico (menos de 0,5 llamadas por segundo no puntúa) | Minutos después del despliegue |

## Recursos

El agente de CI reserva 470m de CPU entre sus cinco contenedores, con límites que suman 5,75 CPU. La cuota de `ci` fija 500m de requests y 6 CPU de límites. El controller reserva 250m, más 10m de su contenedor de recarga. El pod de despliegue, el de la Fase 2, reserva 160m. Los dos agentes no corren al mismo tiempo: el de CI termina antes de que empiece el despliegue.
