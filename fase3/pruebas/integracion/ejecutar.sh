#!/usr/bin/env bash
# Prueba de punta a punta en local (T23): inicio de sesión con PKCE, compra, QR y entrada, desde un Chrome con pantalla de
# teléfono, contra los servicios de verdad (Keycloak, Envoy, monolito, Kafka, PostgreSQL).
# Uso: pruebas/integracion/ejecutar.sh          construye las imágenes (necesita buildx)
#      CONSTRUIR=no pruebas/integracion/ejecutar.sh      usa ticketera/monolito:0.1.0 y ticketera/cliente-web:local
# Requiere Docker con unos 3 GB libres, Node, Chrome, python3 con PyYAML, y npm ci hecho en fase3/cliente-web.
# Crea un proyecto de compose propio, con contraseñas al azar, y al terminar lo borra con sus volúmenes.
# Códigos de salida: 0 pasa, 1 falla, 2 no se puede ejecutar.
set -euo pipefail

AQUI=$(cd "$(dirname "$0")" && pwd)
FASE3=$(cd "$AQUI/../.." && pwd)
FASE2=$(cd "$FASE3/../fase2" && pwd)
EVIDENCIA=${EVIDENCIA:-$FASE3/docs/evidencias/aplicacion/punta-a-punta}
PYTHON=${PYTHON:-python3}
export TRABAJO KEYCLOAK_PUERTO=${KEYCLOAK_PUERTO:-18180}
TRABAJO=$(mktemp -d)

no_se_puede() { echo "NO SE PUEDE EJECUTAR: $1" >&2; exit 2; }
docker compose version >/dev/null 2>&1 || no_se_puede "falta docker compose"
"$PYTHON" -c "import yaml" 2>/dev/null || no_se_puede "falta PyYAML"
[ -d "$FASE3/cliente-web/node_modules/playwright-core" ] || no_se_puede "falta npm ci en fase3/cliente-web"

# Contraseñas de una sola corrida, solo en la carpeta temporal
clave() { od -An -tx1 -N16 /dev/urandom | tr -d ' \n'; }
CLAVE_USUARIOS=$(clave)
cat > "$TRABAJO/env" <<FIN
POSTGRES_USUARIO=ticketera
POSTGRES_CONTRASENA=$(clave)
POSTGRES_BASE=ticketera
KEYCLOAK_BASE=keycloak
KEYCLOAK_BASE_USUARIO=keycloak
KEYCLOAK_BASE_CONTRASENA=$(clave)
KEYCLOAK_ADMIN_USUARIO=admin
KEYCLOAK_ADMIN_CONTRASENA=$(clave)
KEYCLOAK_CONTRASENA_USUARIOS_PRUEBA=$CLAVE_USUARIOS
FIN

componer() {
    docker compose -p t23-integracion --env-file "$TRABAJO/env" --project-directory "$FASE2" \
        -f "$FASE2/docker-compose.yml" -f "$TRABAJO/compose.yaml" "$@"
}
limpiar() {
    componer down -v --remove-orphans >/dev/null 2>&1 || true
    rm -rf "$TRABAJO"
}
trap limpiar EXIT

# compose resuelve las rutas desde fase2: aquí se deja absoluta la del cliente
sed "s#build: ../../cliente-web#build: $FASE3/cliente-web#" "$AQUI/compose.yaml" > "$TRABAJO/compose.yaml"

# La configuración de Envoy sale del chart, no de una copia
docker run --rm -u "$(id -u):$(id -g)" -e HELM_CACHE_HOME=/tmp/c -e HELM_CONFIG_HOME=/tmp/c -e HELM_DATA_HOME=/tmp/c \
    -v "$FASE2/charts:/charts" -w /charts alpine/helm:4.3.3 template fachada fachada -n plataforma |
    "$PYTHON" -c '
import sys, yaml
for d in yaml.safe_load_all(sys.stdin):
    if d and d["kind"] == "ConfigMap" and d["metadata"]["name"].endswith("-envoy"):
        sys.stdout.write(d["data"]["envoy.yaml"])' > "$TRABAJO/envoy.yaml"
[ -s "$TRABAJO/envoy.yaml" ] || no_se_puede "el chart de la fachada no generó envoy.yaml"

# Y las rutas del borde, de las que instala Ansible
"$PYTHON" - "$FASE3/infra/ansible/roles/borde/defaults/main.yml" > "$TRABAJO/rutas.yaml" <<'FIN'
import sys, yaml
rutas = [r for r in yaml.safe_load(open(sys.argv[1]))["borde_rutas"] if r["host"] == "ticketera"]
yaml.safe_dump({"http": {
    "routers": {f"{r['nombre']}-{i}": {"rule": f"PathPrefix(`{p}`)", "service": r["nombre"]}
                for r in rutas for i, p in enumerate(r["rutas"])},
    "services": {r["nombre"]: {"loadBalancer": {"servers": [{"url": f"http://{r['servicio']}:{r['puerto']}"}]}} for r in rutas},
}}, sys.stdout)
FIN
chmod -R a+rX "$TRABAJO"

[ "${CONSTRUIR:-si}" = no ] || componer build monolito cliente-web
levantar() { componer up -d --no-build --wait --wait-timeout 300 "$@"; }
levantar monolito
levantar fachada cliente-web borde

mkdir -p "$EVIDENCIA"
probar() { CLAVE_USUARIOS=$CLAVE_USUARIOS EVIDENCIA=$EVIDENCIA TRABAJO=$TRABAJO node "$AQUI/flujo.mjs" "$1"; }
{
    echo "Punta a punta local, $(date -u +%FT%TZ). No es evidencia de GCP."
    probar compra
    # La misma pantalla cuando la pasarela rechaza el cobro
    export TICKETERA_PAGOS_MODO=RECHAZAR
    levantar --force-recreate --no-deps monolito >/dev/null
    probar rechazo
    # Los registros muestran el mismo id de correlación en la reserva, la orden y los eventos, y nunca un código QR
    echo "Códigos QR en los registros: $(componer logs --no-log-prefix 2>/dev/null | grep -c 'TKT1\.' || true)"
} 2>&1 | tee "$EVIDENCIA/resultado.txt"
grep -q FALLA "$EVIDENCIA/resultado.txt" && exit 1
[ "$(grep -c PASA "$EVIDENCIA/resultado.txt")" -ge 10 ] || exit 1
