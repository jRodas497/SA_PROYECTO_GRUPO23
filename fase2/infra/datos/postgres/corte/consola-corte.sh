#!/bin/sh
# Consola para el corte de datos de Inventario en el clúster: un pod con el cliente de PostgreSQL 18, los scripts de
# servicios/inventario/corte montados en /corte y las dos conexiones (origen y destino) tomadas de Secrets.
# La imagen del servicio no trae psql ni pg_dump, por eso el corte se corre desde aquí.
#
# Uso: infra/datos/postgres/corte/consola-corte.sh <crear|entrar|borrar>
#   crear   ConfigMap corte-inventario con los scripts y pod corte-inventario en el namespace aplicacion
#   entrar  shell dentro del pod, con en_origen y en_destino ya definidos y el directorio de trabajo en /tmp
#   borrar  quita el pod y el ConfigMap (los datos no se tocan)
#
# Conexiones (ningún valor se imprime ni pasa por argumentos):
#   origen   base ticketera con el usuario del Secret monolito-bd, dueño del esquema inventario antes del corte
#   destino  base inventario con el usuario del Secret inventario-bd, dueño de su esquema
# El procedimiento completo, con el orden respecto de la fachada, el monolito y corte.sh, está en README.md.
set -eu

accion=${1:-}
NS=${NS:-aplicacion}
POD=corte-inventario
IMAGEN=${IMAGEN_PSQL:-postgres:18.7-alpine}
# Debe valer lo mismo que el publicador de la outbox del monolito (por defecto 20)
MAXIMO_INTENTOS=${TICKETERA_EVENTOS_MAXIMO_INTENTOS:-20}

RAIZ=$(cd "$(dirname "$0")/../../../.." && pwd)
SCRIPTS="$RAIZ/servicios/inventario/corte"

crear() {
    for archivo in copiar_inventario.sh equivalencia.sql filas_publicables.sql pausar_escrituras.sql reanudar_escrituras.sql; do
        [ -f "$SCRIPTS/$archivo" ] || { echo "falta $SCRIPTS/$archivo" >&2; exit 1; }
    done
    for secreto in monolito-bd inventario-bd; do
        kubectl -n "$NS" get secret "$secreto" >/dev/null 2>&1 || {
            echo "falta el Secret $secreto en $NS (infra/secretos/crear-secretos.sh)" >&2; exit 1; }
    done
    kubectl -n "$NS" get configmap plataforma-direcciones >/dev/null 2>&1 || {
        echo "falta el ConfigMap plataforma-direcciones en $NS (infra/k8s/direcciones.sh)" >&2; exit 1; }

    # Funciones de conexión del README de Inventario; el shell interactivo las carga por la variable ENV
    funciones=$(mktemp)
    trap 'rm -f "$funciones"' EXIT
    cat > "$funciones" <<'EOF'
# Conexiones para psql (servicios/inventario/corte/README.md)
en_origen() {
    PGHOST="$CORTE_ORIGEN_HOST" PGPORT="${CORTE_ORIGEN_PUERTO:-5432}" PGDATABASE="$CORTE_ORIGEN_BASE" \
        PGUSER="$CORTE_ORIGEN_USUARIO" PGPASSWORD="$CORTE_ORIGEN_CONTRASENA" psql -X -v ON_ERROR_STOP=1 -f "$1"
}
en_destino() {
    PGHOST="$CORTE_DESTINO_HOST" PGPORT="${CORTE_DESTINO_PUERTO:-5432}" PGDATABASE="$CORTE_DESTINO_BASE" \
        PGUSER="$CORTE_DESTINO_USUARIO" PGPASSWORD="$CORTE_DESTINO_CONTRASENA" psql -X -v ON_ERROR_STOP=1 -f "$1"
}
cd /tmp
EOF

    kubectl -n "$NS" create configmap corte-inventario \
        --from-file="$SCRIPTS/copiar_inventario.sh" \
        --from-file="$SCRIPTS/equivalencia.sql" \
        --from-file="$SCRIPTS/filas_publicables.sql" \
        --from-file="$SCRIPTS/pausar_escrituras.sql" \
        --from-file="$SCRIPTS/reanudar_escrituras.sql" \
        --from-file=funciones.sh="$funciones" \
        --dry-run=client -o yaml | kubectl apply -f -

    # Cumple Pod Security restricted: usuario postgres (70) de la imagen, sin privilegios y raíz de solo lectura
    kubectl apply -f - <<EOF
apiVersion: v1
kind: Pod
metadata:
  name: $POD
  namespace: $NS
  labels:
    app.kubernetes.io/name: $POD
    app.kubernetes.io/part-of: ticketera
    ticketera.io/capa: datos
spec:
  restartPolicy: Never
  # Se apaga solo a las 4 horas si nadie lo borra
  activeDeadlineSeconds: 14400
  automountServiceAccountToken: false
  enableServiceLinks: false
  securityContext:
    runAsNonRoot: true
    runAsUser: 70
    runAsGroup: 70
    fsGroup: 70
    seccompProfile:
      type: RuntimeDefault
  containers:
    - name: psql
      image: $IMAGEN
      command: ["sleep", "14400"]
      workingDir: /tmp
      env:
        - { name: HOME, value: /tmp }
        - { name: ENV, value: /corte/funciones.sh }
        - { name: PSQL_HISTORY, value: /dev/null }
        - { name: TICKETERA_EVENTOS_MAXIMO_INTENTOS, value: "$MAXIMO_INTENTOS" }
        - name: CORTE_ORIGEN_HOST
          valueFrom: { configMapKeyRef: { name: plataforma-direcciones, key: POSTGRES_HOST } }
        - name: CORTE_ORIGEN_PUERTO
          valueFrom: { configMapKeyRef: { name: plataforma-direcciones, key: POSTGRES_PUERTO } }
        - { name: CORTE_ORIGEN_BASE, value: ticketera }
        - name: CORTE_ORIGEN_USUARIO
          valueFrom: { secretKeyRef: { name: monolito-bd, key: usuario } }
        - name: CORTE_ORIGEN_CONTRASENA
          valueFrom: { secretKeyRef: { name: monolito-bd, key: contrasena } }
        - name: CORTE_DESTINO_HOST
          valueFrom: { configMapKeyRef: { name: plataforma-direcciones, key: POSTGRES_HOST } }
        - name: CORTE_DESTINO_PUERTO
          valueFrom: { configMapKeyRef: { name: plataforma-direcciones, key: POSTGRES_PUERTO } }
        - { name: CORTE_DESTINO_BASE, value: inventario }
        - name: CORTE_DESTINO_USUARIO
          valueFrom: { secretKeyRef: { name: inventario-bd, key: usuario } }
        - name: CORTE_DESTINO_CONTRASENA
          valueFrom: { secretKeyRef: { name: inventario-bd, key: contrasena } }
      resources:
        requests: { cpu: 50m, memory: 64Mi }
        limits: { cpu: 500m, memory: 256Mi }
      securityContext:
        allowPrivilegeEscalation: false
        readOnlyRootFilesystem: true
        capabilities:
          drop: ["ALL"]
      volumeMounts:
        - { name: scripts, mountPath: /corte, readOnly: true }
        - { name: tmp, mountPath: /tmp }
  volumes:
    - name: scripts
      configMap:
        name: corte-inventario
        defaultMode: 0555
    - name: tmp
      emptyDir:
        sizeLimit: 1Gi
EOF
    kubectl -n "$NS" wait --for=condition=Ready "pod/$POD" --timeout=180s
    echo "Listo. Entrar con: $0 entrar"
}

case "$accion" in
    crear) crear ;;
    entrar) exec kubectl -n "$NS" exec -it "$POD" -- sh ;;
    borrar)
        kubectl -n "$NS" delete pod "$POD" --ignore-not-found --wait=false
        kubectl -n "$NS" delete configmap corte-inventario --ignore-not-found
        ;;
    *) echo "uso: $0 <crear|entrar|borrar>" >&2; exit 2 ;;
esac
