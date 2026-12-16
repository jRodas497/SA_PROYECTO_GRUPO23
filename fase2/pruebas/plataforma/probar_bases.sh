#!/usr/bin/env bash
# Prueba local de las bases por servicio (T19) con la misma imagen de PostgreSQL del clúster, sin Kubernetes.
# Arranca PostgreSQL como en el StatefulSet (usuario 70, raíz de solo lectura), ejecuta infra/datos/postgres/crear-bases.sh,
# aplica las migraciones reales de la Fase 1 con los roles nuevos y comprueba:
# aislamiento entre bases, roles sin privilegios, corte y rollback del acceso del monolito, idempotencia y rotación de contraseñas.
# Uso: pruebas/plataforma/probar_bases.sh      Requiere Docker. Códigos de salida: 0 pasa, 1 falla, 2 no se puede ejecutar.
set -euo pipefail

FASE=$(cd "$(dirname "$0")/../.." && pwd)
IMAGEN=${IMAGEN_POSTGRES:-postgres:18.7-alpine}
CORRIDA="bases-$(date -u +%Y%m%dT%H%M%SZ)"
EVIDENCIA=${EVIDENCIA:-$FASE/docs/evidencias/plataforma/$CORRIDA.txt}
RED="ticketera-bases-$$"
SERVIDOR="pg-$$"
CLIENTE="cliente-pg-$$"
FALLAS=0

command -v docker >/dev/null || { echo "NO SE PUEDE EJECUTAR: falta docker" >&2; exit 2; }
mkdir -p "$(dirname "$EVIDENCIA")"
exec > >(tee "$EVIDENCIA") 2>&1

limpiar() {
    docker rm -f "$SERVIDOR" "$CLIENTE" >/dev/null 2>&1 || true
    docker network rm "$RED" >/dev/null 2>&1 || true
}
trap limpiar EXIT

# Contraseñas de un solo uso; nunca se imprimen
aleatoria() { head -c 18 /dev/urandom | base64 | tr -d '/+='; }
C_ADMIN=$(aleatoria); C_MONOLITO=$(aleatoria); C_INVENTARIO=$(aleatoria); C_PAGOS=$(aleatoria); C_KEYCLOAK=$(aleatoria)

# como ROL CONTRASENA BASE: psql desde otro contenedor por la red, igual que un pod (sin confianza local)
como() {
    local rol=$1 contrasena=$2 base=$3; shift 3
    docker exec -i -e PGHOST="$SERVIDOR" -e PGUSER="$rol" -e PGPASSWORD="$contrasena" -e PGDATABASE="$base" \
        -e PGCONNECT_TIMEOUT=5 "$CLIENTE" psql -X -A -t -v ON_ERROR_STOP=1 -q "$@"
}
admin() { como administrador "$C_ADMIN" "$@"; }

# crear_bases ejecuta el script real del Job con las contraseñas actuales
crear_bases() {
    docker exec -i -e PGHOST="$SERVIDOR" -e PGUSER=administrador -e PGPASSWORD="$C_ADMIN" \
        -e CONTRASENA_MONOLITO="$C_MONOLITO" -e CONTRASENA_INVENTARIO="$C_INVENTARIO" \
        -e CONTRASENA_PAGOS="$C_PAGOS" -e CONTRASENA_KEYCLOAK="$C_KEYCLOAK" \
        "$CLIENTE" sh -s < "$FASE/infra/datos/postgres/crear-bases.sh"
}

# corte ejecuta corte.sh como administrador, igual que kubectl exec en el pod
corte() {
    docker exec -i -e PGHOST="$SERVIDOR" -e PGUSER=administrador -e PGPASSWORD="$C_ADMIN" \
        "$CLIENTE" sh -s "$@" < "$FASE/infra/datos/postgres/corte/corte.sh"
}

# migrar aplica en orden los .sql de un módulo de la Fase 1 con el search_path que usa Flyway
migrar() {
    local rol=$1 contrasena=$2 base=$3 modulo=$4 archivo
    for archivo in $(find "$FASE" -path "*/src/main/resources/db/migration/$modulo/*.sql" -not -path "*/target/*" | sort -V); do
        docker exec -i -e PGHOST="$SERVIDOR" -e PGUSER="$rol" -e PGPASSWORD="$contrasena" -e PGDATABASE="$base" \
            -e PGOPTIONS="-c search_path=$modulo" "$CLIENTE" psql -X -q -v ON_ERROR_STOP=1 < "$archivo" >/dev/null \
            || return 1
    done
}

esperar() {
    local descripcion=$1 obtenido=$2 esperado=$3
    if [ "$obtenido" = "$esperado" ]; then
        echo "PASA  $descripcion: $obtenido"
    else
        echo "FALLA $descripcion: obtenido '$obtenido', esperado '$esperado'"
        FALLAS=$((FALLAS + 1))
    fi
}

# resultado ejecuta un comando y devuelve "ok" o "error"
resultado() { if "$@" >/dev/null 2>&1; then echo ok; else echo error; fi; }

echo "Prueba de bases por servicio $CORRIDA"
echo "Commit: $(git -C "$FASE" rev-parse --short=12 HEAD 2>/dev/null || echo desconocido) (más cambios sin commit, si los hay)"
echo "Imagen: $IMAGEN"
echo

docker network create "$RED" >/dev/null
docker run -d --name "$SERVIDOR" --network "$RED" \
    --user 70:70 --read-only --cap-drop ALL --security-opt no-new-privileges \
    --tmpfs /var/run/postgresql:uid=70,gid=70 --tmpfs /tmp:uid=70,gid=70 --tmpfs /var/lib/postgresql:uid=70,gid=70 \
    -e POSTGRES_USER=administrador -e POSTGRES_PASSWORD="$C_ADMIN" -e POSTGRES_DB=postgres \
    "$IMAGEN" >/dev/null
docker run -d --name "$CLIENTE" --network "$RED" --entrypoint sleep "$IMAGEN" 600 >/dev/null
for _ in $(seq 1 60); do
    if admin postgres -c 'SELECT 1' >/dev/null 2>&1; then break; fi
    sleep 1
done

echo "== 1. Crear bases y roles (dos veces: el script es idempotente)"
esperar "Primera ejecución de crear-bases.sh" "$(resultado crear_bases)" "ok"
esperar "Segunda ejecución de crear-bases.sh" "$(resultado crear_bases)" "ok"
crear_bases | sed -n '/Bases y roles listos/,$p' | sed 's/^/      /'
esperar "Ningún rol de servicio es superusuario ni crea bases o roles" \
    "$(admin postgres -c "SELECT count(*) FROM pg_roles WHERE rolname IN ('monolito','inventario','pagos','keycloak') AND (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls)")" "0"

echo
echo "== 2. Cada rol entra solo a su base"
declare -A CONTRASENA=([monolito]=$C_MONOLITO [inventario]=$C_INVENTARIO [pagos]=$C_PAGOS [keycloak]=$C_KEYCLOAK)
declare -A PROPIA=([monolito]=ticketera [inventario]=inventario [pagos]=pagos [keycloak]=keycloak)
for rol in monolito inventario pagos keycloak; do
    for base in ticketera inventario pagos keycloak; do
        if [ "${PROPIA[$rol]}" = "$base" ]; then esperado=ok; else esperado=error; fi
        esperar "$rol -> base $base" "$(resultado como "$rol" "${CONTRASENA[$rol]}" "$base" -c 'SELECT 1')" "$esperado"
    done
done
esperar "Contraseña incorrecta rechazada (la prueba no usa confianza local)" \
    "$(resultado como monolito "incorrecta" ticketera -c 'SELECT 1')" "error"

echo
echo "== 3. Migraciones reales de la Fase 1 con los roles nuevos"
for modulo in catalogo inventario ordenes pagos notificaciones; do
    esperar "monolito migra el esquema $modulo en ticketera" \
        "$(resultado migrar monolito "$C_MONOLITO" ticketera "$modulo")" "ok"
done
esperar "inventario migra su esquema en su base" "$(resultado migrar inventario "$C_INVENTARIO" inventario inventario)" "ok"
esperar "pagos migra su esquema en su base" "$(resultado migrar pagos "$C_PAGOS" pagos pagos)" "ok"
# Datos de prueba en el esquema que se va a cortar
como monolito "$C_MONOLITO" ticketera -c "CREATE TABLE inventario.prueba_corte (id int PRIMARY KEY); INSERT INTO inventario.prueba_corte VALUES (1), (2), (3);"
TABLAS_INVENTARIO=$(admin ticketera -c "SELECT count(*) FROM pg_tables WHERE schemaname = 'inventario'")

echo
echo "== 4. Corte: el monolito pierde el acceso a ticketera.inventario"
esperar "corte.sh inventario revocar" "$(resultado corte inventario revocar)" "ok"
corte inventario estado | sed 's/^/      /'
esperar "monolito no lee inventario.asientos_evento" \
    "$(resultado como monolito "$C_MONOLITO" ticketera -c 'SELECT count(*) FROM inventario.asientos_evento')" "error"
esperar "monolito no escribe inventario.prueba_corte" \
    "$(resultado como monolito "$C_MONOLITO" ticketera -c 'INSERT INTO inventario.prueba_corte VALUES (4)')" "error"
esperar "monolito no puede crear tablas en el esquema cortado" \
    "$(resultado como monolito "$C_MONOLITO" ticketera -c 'CREATE TABLE inventario.otra (id int)')" "error"
esperar "monolito sigue usando catalogo" \
    "$(resultado como monolito "$C_MONOLITO" ticketera -c 'SELECT count(*) FROM catalogo.evento')" "ok"
esperar "monolito sigue usando pagos (aún sin cortar)" \
    "$(resultado como monolito "$C_MONOLITO" ticketera -c 'SELECT count(*) FROM pagos.pagos')" "ok"
esperar "Los datos del esquema cortado se conservan" "$(admin ticketera -c 'SELECT count(*) FROM inventario.prueba_corte')" "3"
esperar "Se conservan todas las tablas del esquema" \
    "$(admin ticketera -c "SELECT count(*) FROM pg_tables WHERE schemaname = 'inventario'")" "$TABLAS_INVENTARIO"
esperar "crear-bases.sh repetido no devuelve el acceso" "$(resultado crear_bases)" "ok"
esperar "  ... y el monolito sigue sin acceso" \
    "$(resultado como monolito "$C_MONOLITO" ticketera -c 'SELECT count(*) FROM inventario.prueba_corte')" "error"
esperar "El servicio de Inventario sigue usando su propia base" \
    "$(resultado como inventario "$C_INVENTARIO" inventario -c 'SELECT count(*) FROM inventario.asientos_evento')" "ok"

echo
echo "== 5. Rollback de permisos: corte.sh inventario restaurar"
esperar "corte.sh inventario restaurar" "$(resultado corte inventario restaurar)" "ok"
esperar "monolito vuelve a leer" "$(como monolito "$C_MONOLITO" ticketera -c 'SELECT count(*) FROM inventario.prueba_corte')" "3"
esperar "monolito vuelve a escribir" \
    "$(resultado como monolito "$C_MONOLITO" ticketera -c 'INSERT INTO inventario.prueba_corte VALUES (4)')" "ok"
esperar "Todas las tablas vuelven al monolito" \
    "$(admin ticketera -c "SELECT count(*) FROM pg_tables WHERE schemaname = 'inventario' AND tableowner <> 'monolito'")" "0"

echo
echo "== 6. Corte de pagos con una columna identity y una secuencia suelta"
como monolito "$C_MONOLITO" ticketera -c "CREATE TABLE pagos.con_identity (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY); CREATE SEQUENCE pagos.suelta;"
esperar "corte.sh pagos revocar" "$(resultado corte pagos revocar)" "ok"
esperar "monolito no usa la secuencia suelta" \
    "$(resultado como monolito "$C_MONOLITO" ticketera -c "SELECT nextval('pagos.suelta')")" "error"
esperar "corte.sh pagos restaurar" "$(resultado corte pagos restaurar)" "ok"
esperar "monolito vuelve a usar la secuencia" \
    "$(resultado como monolito "$C_MONOLITO" ticketera -c "SELECT nextval('pagos.suelta')")" "ok"

echo
echo "== 7. Rotación de contraseña con crear-bases.sh"
ANTERIOR=$C_PAGOS
C_PAGOS=$(aleatoria)
esperar "crear-bases.sh con contraseña nueva de pagos" "$(resultado crear_bases)" "ok"
esperar "La contraseña anterior ya no sirve" "$(resultado como pagos "$ANTERIOR" pagos -c 'SELECT 1')" "error"
esperar "La contraseña nueva sirve" "$(resultado como pagos "$C_PAGOS" pagos -c 'SELECT 1')" "ok"
esperar "Los datos de pagos siguen ahí" "$(resultado como pagos "$C_PAGOS" pagos -c 'SELECT count(*) FROM pagos.pagos')" "ok"

echo
if [ "$FALLAS" -eq 0 ]; then
    echo "RESULTADO: PASA"
    echo "Evidencia: ${EVIDENCIA#"$FASE"/}"
    exit 0
fi
echo "RESULTADO: FALLA ($FALLAS comprobaciones)"
exit 1
