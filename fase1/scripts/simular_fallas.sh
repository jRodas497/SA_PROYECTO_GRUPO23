#!/usr/bin/env bash
# Simula fallas de autorización, audiencia y llaves en el realm ticketera del Keycloak en ejecución, y las restaura
set -eu

# Carpeta que contiene el docker-compose.yml
CARPETA=$(cd "$(dirname "$0")/.." && pwd)

# Sesión de administración dentro del contenedor, con las credenciales expandidas allá, y la función kc para usarla
read -r -d '' PRELUDIO <<'GUION' || true
set -eu
sesion=$(mktemp -d)
trap 'rm -rf "$sesion"' EXIT
kc() {
    local salida=0
    /opt/keycloak/bin/kcadm.sh "$@" --config "$sesion/kcadm.config" 2>"$sesion/errores" || salida=$?
    sed '/^$/d' "$sesion/errores" >&2
    return $salida
}
KC_CLI_PASSWORD="$KC_BOOTSTRAP_ADMIN_PASSWORD" /opt/keycloak/bin/kcadm.sh config credentials \
    --config "$sesion/kcadm.config" --server http://localhost:8080 --realm master \
    --user "$KC_BOOTSTRAP_ADMIN_USERNAME" >/dev/null 2>&1 \
    || { echo "No se pudo abrir la sesión de administración en Keycloak" >&2; exit 1; }
GUION

# Impresión de las llaves activas a partir de la respuesta de Keycloak, precedida del texto que la acompañe
read -r -d '' MOSTRAR_LLAVES <<'PYTHON' || true
import json, sys
texto, _, cola = sys.stdin.read().partition("=== llaves\n")
print(texto, end="")
datos = json.loads(cola)
print("llaves activas:")
for llave in sorted(datos["keys"], key=lambda k: (k["algorithm"], -k["providerPriority"])):
    if llave["status"] == "ACTIVE":
        firma = llave["algorithm"] == "RS256" and datos["active"].get("RS256") == llave["kid"]
        print(f"  {llave['algorithm']:<8} {llave['use']}  kid={llave['kid'][:8]}  prioridad={llave['providerPriority']}"
              + ("  <- firma los tokens" if firma else ""))
PYTHON

# Decisión sobre las llaves RS256: prioridad de la nueva o ids que se pueden borrar sin dejar el realm sin llaves
read -r -d '' DECIDIR <<'PYTHON' || true
import json, sys

def negar(motivo):
    sys.exit(motivo + " No se modificó nada.")

accion = sys.argv[1]
datos = json.load(sys.stdin)
llaves = [k for k in datos["llaves"]["keys"] if k["algorithm"] == "RS256" and k["use"] == "SIG"]
activas = {k["providerId"]: k["providerPriority"] for k in llaves if k["status"] == "ACTIVE"}
proveedores = {c["id"]: c["name"] for c in datos["componentes"]
               if c["providerId"] in ("rsa", "rsa-generated")
               and c.get("config", {}).get("algorithm", ["RS256"]) == ["RS256"]}
rotados = {i for i, nombre in proveedores.items() if nombre.startswith("rsa-rotada-")}
firmante = next((k["providerId"] for k in llaves if k["kid"] == datos["llaves"]["active"].get("RS256")), None)

if accion == "rotar":
    if len(proveedores) > 1:
        negar("Ya hay más de un proveedor RS256; use llave-retirar o llave-restaurar.")
    print(max((k["providerPriority"] for k in llaves), default=100) + 100)
    sys.exit()

if firmante not in activas:
    negar("No hay una llave RS256 activa firmando.")
if accion == "retirar":
    if firmante not in rotados:
        negar("La llave que firma no es una rotada; ejecute antes llave-rotar.")
    conservar = firmante
else:
    originales = [i for i in proveedores if i not in rotados and i in activas]
    conservar = max(originales, key=activas.get) if originales else firmante
sobran = [i for i in proveedores if i != conservar]
if not sobran and accion == "retirar":
    negar("Solo hay un proveedor RS256 y no se puede borrar.")
if not sobran:
    print("Ya hay un solo proveedor RS256; no hay nada que borrar.", file=sys.stderr)
print(" ".join(sobran))
PYTHON

# ayuda describe los subcomandos y advierte que modifican el Keycloak en ejecución
ayuda() {
    cat <<'TEXTO'
Uso: simular_fallas.sh SUBCOMANDO [USUARIO]

ATENCIÓN: salvo estado y --ayuda, los subcomandos MODIFICAN el Keycloak en ejecución,
siempre sobre el realm ticketera. Cada falla tiene su restauración.

  estado                  Solo lectura: roles de los usuarios de prueba, audiencia de
                          ticketera-web y llaves activas.
  rol-quitar USUARIO      Quita el rol a comprador1, organizador1 o admin1.
  rol-restaurar USUARIO   Devuelve a ese usuario el rol que le corresponde.
  audiencia-cambiar       Emite los tokens con la audiencia otra-audiencia.
  audiencia-restaurar     Vuelve a la audiencia ticketera-monolito.
  llave-rotar             Crea una llave RSA con más prioridad; la anterior sigue publicada.
  llave-retirar           Borra la llave anterior y deja la nueva.
  llave-restaurar         Deja una sola llave RS256: la original si todavía existe,
                          o la nueva si la original ya se retiró.
  --ayuda                 Muestra este texto.

Los cambios de roles y de audiencia se ven en los tokens que se pidan después.
Una llave borrada ya no se puede recuperar. El monolito la puede seguir aceptando
hasta 5 minutos, o hasta que le llegue un token con un kid nuevo.

Necesita Keycloak levantado con Compose y python3.
TEXTO
}

# en_keycloak ejecuta dentro del contenedor el guion recibido por la entrada estándar, con los argumentos dados
en_keycloak() {
    local guion
    guion=$(cat)
    (cd "$CARPETA" && docker compose exec -T keycloak sh -c "$PRELUDIO
$guion" sh "$@" </dev/null)
}

# rol_de devuelve el rol de realm que corresponde a un usuario de prueba
rol_de() {
    case "$1" in
        comprador1) echo comprador ;;
        organizador1) echo organizador-staff ;;
        admin1) echo administrador ;;
        *) echo "Usuario desconocido: '$1'. Use comprador1, organizador1 o admin1." >&2; return 2 ;;
    esac
}

# cambiar_rol agrega o quita a un usuario su rol y muestra los roles que le quedan
cambiar_rol() {
    local rol
    rol=$(rol_de "$2")
    en_keycloak "$1" "$2" "$rol" <<'GUION'
kc "$1" -r ticketera --uusername "$2" --rolename "$3"
roles=$(kc get-roles -r ticketera --uusername "$2" --fields name --format csv --noquotes)
echo "roles de $2:" $roles
GUION
}

# cambiar_audiencia escribe la audiencia del mapper de ticketera-web y muestra el valor resultante
cambiar_audiencia() {
    en_keycloak "$1" <<'GUION'
cliente=$(kc get clients -r ticketera -q clientId=ticketera-web --fields id --format csv --noquotes)
mapper=""
for fila in $(kc get "clients/$cliente/protocol-mappers/models" -r ticketera --fields id,name --format csv --noquotes); do
    case "$fila" in *,audiencia-monolito) mapper=${fila%%,*} ;; esac
done
[ -n "$mapper" ] || { echo "No existe el mapper audiencia-monolito" >&2; exit 1; }
kc update "clients/$cliente/protocol-mappers/models/$mapper" -r ticketera -s "config.\"included.custom.audience\"=$1"
valor=$(kc get "clients/$cliente/protocol-mappers/models/$mapper" -r ticketera |
    sed -n 's/.*"included.custom.audience" *: *"\([^"]*\)".*/\1/p')
echo "audiencia: $valor"
GUION
}

# estado muestra los roles, la audiencia y las llaves activas sin modificar nada
estado() {
    local datos
    datos=$(en_keycloak <<'GUION'
for usuario in comprador1 organizador1 admin1; do
    roles=$(kc get-roles -r ticketera --uusername "$usuario" --fields name --format csv --noquotes)
    echo "roles de $usuario:" $roles
done
cliente=$(kc get clients -r ticketera -q clientId=ticketera-web --fields id --format csv --noquotes)
mappers=$(kc get "clients/$cliente/protocol-mappers/models" -r ticketera)
echo "audiencia: $(echo "$mappers" | sed -n 's/.*"included.custom.audience" *: *"\([^"]*\)".*/\1/p')"
echo "=== llaves"
kc get keys -r ticketera
GUION
    )
    printf '%s' "$datos" | python3 -I -c "$MOSTRAR_LLAVES"
}

# mostrar_llaves muestra solo las llaves activas
mostrar_llaves() {
    local datos
    datos=$(en_keycloak <<'GUION'
echo "=== llaves"
kc get keys -r ticketera
GUION
    )
    printf '%s' "$datos" | python3 -I -c "$MOSTRAR_LLAVES"
}

# decidir_llaves consulta proveedores y llaves, y devuelve lo que corresponde a la acción indicada
decidir_llaves() {
    local datos
    datos=$(en_keycloak <<'GUION'
echo '{"componentes":'
kc get components -r ticketera -q type=org.keycloak.keys.KeyProvider --fields 'id,name,providerId,config(*)'
echo ',"llaves":'
kc get keys -r ticketera
echo '}'
GUION
    )
    printf '%s' "$datos" | python3 -I -c "$DECIDIR" "$1"
}

# rotar_llave crea un proveedor RSA con prioridad mayor que la de los existentes
rotar_llave() {
    local prioridad
    prioridad=$(decidir_llaves rotar)
    en_keycloak "rsa-rotada-$(date +%s)" "$prioridad" <<'GUION'
realm=$(kc get realms/ticketera --fields id --format csv --noquotes)
kc create components -r ticketera -s "name=$1" -s providerId=rsa-generated \
    -s providerType=org.keycloak.keys.KeyProvider -s "parentId=$realm" -s "config.priority=[\"$2\"]" \
    -s 'config.enabled=["true"]' -s 'config.active=["true"]' -s 'config.algorithm=["RS256"]'
GUION
    mostrar_llaves
}

# borrar_llaves elimina los proveedores que la acción indicada permite borrar
# shellcheck disable=SC2086
borrar_llaves() {
    local sobran
    sobran=$(decidir_llaves "$1")
    en_keycloak $sobran <<'GUION'
for id in "$@"; do
    kc delete "components/$id" -r ticketera
done
GUION
    mostrar_llaves
}

# Selección del subcomando
case "${1:-}" in
    --ayuda | -h | --help) ayuda ;;
    estado) estado ;;
    rol-quitar) cambiar_rol remove-roles "${2:-}" ;;
    rol-restaurar) cambiar_rol add-roles "${2:-}" ;;
    audiencia-cambiar) cambiar_audiencia otra-audiencia ;;
    audiencia-restaurar) cambiar_audiencia ticketera-monolito ;;
    llave-rotar) rotar_llave ;;
    llave-retirar) borrar_llaves retirar ;;
    llave-restaurar) borrar_llaves restaurar ;;
    *) ayuda >&2; exit 2 ;;
esac
