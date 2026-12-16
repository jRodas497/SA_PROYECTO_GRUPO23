#!/bin/sh
# Crea o actualiza las bases y los roles exclusivos de cada dueño (monolito, inventario, pagos y keycloak).
# Es idempotente: se puede repetir para rotar contraseñas sin tocar datos ni deshacer un corte ya hecho.
# Variables: PGHOST, PGPORT, PGUSER y PGPASSWORD (administrador) y CONTRASENA_MONOLITO, CONTRASENA_INVENTARIO,
# CONTRASENA_PAGOS y CONTRASENA_KEYCLOAK. Lo ejecuta el Job postgres-bases; también sirve con psql local.
set -eu

# Sin los NOTICE de "ya existe" en las ejecuciones repetidas
export PGOPTIONS="${PGOPTIONS:-} -c client_min_messages=warning"

: "${CONTRASENA_MONOLITO:?falta CONTRASENA_MONOLITO}"
: "${CONTRASENA_INVENTARIO:?falta CONTRASENA_INVENTARIO}"
: "${CONTRASENA_PAGOS:?falta CONTRASENA_PAGOS}"
: "${CONTRASENA_KEYCLOAK:?falta CONTRASENA_KEYCLOAK}"

# Espera a que PostgreSQL acepte conexiones (el Job puede arrancar antes que el StatefulSet)
intentos=0
until pg_isready -q -d postgres; do
    intentos=$((intentos + 1))
    if [ "$intentos" -ge 60 ]; then
        echo "PostgreSQL no responde en ${PGHOST:-local}:${PGPORT:-5432}" >&2
        exit 1
    fi
    sleep 2
done

# Las contraseñas viajan como variables de psql y nunca aparecen en la línea de comandos ni en el registro
psql -X -v ON_ERROR_STOP=1 -d postgres \
    -v c_monolito="$CONTRASENA_MONOLITO" \
    -v c_inventario="$CONTRASENA_INVENTARIO" \
    -v c_pagos="$CONTRASENA_PAGOS" \
    -v c_keycloak="$CONTRASENA_KEYCLOAK" <<'SQL'
-- Roles sin privilegios especiales: cada uno solo administra su propia base
SELECT format('CREATE ROLE %I LOGIN', r) FROM unnest(ARRAY['monolito', 'inventario', 'pagos', 'keycloak']) AS r
 WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = r) \gexec

ALTER ROLE monolito   WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'c_monolito';
ALTER ROLE inventario WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'c_inventario';
ALTER ROLE pagos      WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'c_pagos';
ALTER ROLE keycloak   WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'c_keycloak';

-- Una base por dueño: ticketera es del monolito (Catálogo, Órdenes, Notificaciones y lo que aún no se cortó)
SELECT format('CREATE DATABASE %I OWNER %I', b, d)
  FROM (VALUES ('ticketera', 'monolito'), ('inventario', 'inventario'), ('pagos', 'pagos'), ('keycloak', 'keycloak')) AS t(b, d)
 WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = b) \gexec

-- Nadie más que su dueño se conecta a cada base
REVOKE ALL ON DATABASE ticketera, inventario, pagos, keycloak FROM PUBLIC;
SQL

# Esquemas de cada base. CREATE SCHEMA IF NOT EXISTS no cambia el dueño de uno existente: un corte ya hecho se respeta
psql -X -v ON_ERROR_STOP=1 -d ticketera <<'SQL'
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
CREATE SCHEMA IF NOT EXISTS catalogo AUTHORIZATION monolito;
CREATE SCHEMA IF NOT EXISTS ordenes AUTHORIZATION monolito;
CREATE SCHEMA IF NOT EXISTS notificaciones AUTHORIZATION monolito;
-- Inventario y Pagos viven aquí hasta su corte; después corte.sh los pasa al administrador y le quita el acceso al monolito
CREATE SCHEMA IF NOT EXISTS inventario AUTHORIZATION monolito;
CREATE SCHEMA IF NOT EXISTS pagos AUTHORIZATION monolito;
SQL

psql -X -v ON_ERROR_STOP=1 -d inventario <<'SQL'
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
CREATE SCHEMA IF NOT EXISTS inventario AUTHORIZATION inventario;
SQL

psql -X -v ON_ERROR_STOP=1 -d pagos <<'SQL'
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
CREATE SCHEMA IF NOT EXISTS pagos AUTHORIZATION pagos;
SQL

# Keycloak usa el esquema public de su base; como dueño de la base puede crear en él
psql -X -v ON_ERROR_STOP=1 -d keycloak -c 'ALTER SCHEMA public OWNER TO keycloak;'

echo "Bases y roles listos:"
psql -X -A -t -d postgres -c "SELECT datname || ' -> ' || pg_get_userbyid(datdba) FROM pg_database WHERE datname IN ('ticketera', 'inventario', 'pagos', 'keycloak') ORDER BY 1"
