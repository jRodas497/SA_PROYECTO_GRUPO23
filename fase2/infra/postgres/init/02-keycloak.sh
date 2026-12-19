#!/bin/sh
# Crea el rol y la base exclusivos de Keycloak con los valores recibidos por variables de entorno
set -eu

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
    -v keycloak_usuario="$KEYCLOAK_BASE_USUARIO" \
    -v keycloak_contrasena="$KEYCLOAK_BASE_CONTRASENA" \
    -v keycloak_base="$KEYCLOAK_BASE" <<'SQL'
CREATE ROLE :"keycloak_usuario" LOGIN PASSWORD :'keycloak_contrasena';
CREATE DATABASE :"keycloak_base" OWNER :"keycloak_usuario";
SQL
