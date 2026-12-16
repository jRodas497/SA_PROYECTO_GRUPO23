#!/usr/bin/env bash
# Prueba de infra/secretos/crear-secretos.sh sin clúster: usa un kubectl simulado que guarda los Secrets en disco
# y registra los argumentos de cada llamada. Comprueba:
# la misma contraseña en datos y en el namespace que la usa, idempotencia, rotación, conservación de valores existentes
# y que ningún valor aparece en la salida ni en los argumentos de kubectl.
# Uso: pruebas/plataforma/probar_secretos.sh     Requiere python3 con PyYAML. Códigos: 0 pasa, 1 falla.
set -uo pipefail

FASE=$(cd "$(dirname "$0")/../.." && pwd)
CORRIDA="secretos-$(date -u +%Y%m%dT%H%M%SZ)"
EVIDENCIA=${EVIDENCIA:-$FASE/docs/evidencias/plataforma/$CORRIDA.txt}
TRABAJO=$(mktemp -d)
FALLAS=0
mkdir -p "$(dirname "$EVIDENCIA")"
exec > >(tee "$EVIDENCIA") 2>&1
trap 'rm -rf "$TRABAJO"' EXIT

# kubectl simulado: get secret [-o jsonpath={.data.CLAVE}] y apply -f - con un Secret
mkdir -p "$TRABAJO/bin" "$TRABAJO/almacen"
cat > "$TRABAJO/bin/kubectl" <<'EOF'
#!/usr/bin/env python3
import base64, json, os, sys, yaml
almacen = os.environ["ALMACEN"]
with open(os.path.join(almacen, "argumentos.log"), "a") as f:
    f.write(json.dumps(sys.argv[1:]) + "\n")
a = sys.argv[1:]
ns = None
if a[:1] == ["-n"]:
    ns, a = a[1], a[2:]
def ruta(n, nombre): return os.path.join(almacen, f"{n}__{nombre}.json")
if a[:2] == ["get", "secret"]:
    p = ruta(ns, a[2])
    if not os.path.exists(p): sys.exit(1)
    datos = json.load(open(p))
    if "-o" in a:
        clave = a[a.index("-o") + 1].split("{.data.")[1].rstrip("}")
        sys.stdout.write(datos.get(clave, ""))
    sys.exit(0)
if a[:2] == ["apply", "-f"]:
    d = yaml.safe_load(sys.stdin)
    json.dump(d["data"], open(ruta(d["metadata"]["namespace"], d["metadata"]["name"]), "w"))
    sys.exit(0)
sys.exit(2)
EOF
chmod +x "$TRABAJO/bin/kubectl"
export PATH="$TRABAJO/bin:$PATH" ALMACEN="$TRABAJO/almacen"

leer() { python3 -c 'import base64,json,sys; print(base64.b64decode(json.load(open(sys.argv[1]))[sys.argv[2]]).decode())' \
    "$ALMACEN/$1__$2.json" "$3"; }
esperar() {
    if [ "$2" = "$3" ]; then echo "PASA  $1"; else echo "FALLA $1: obtenido '$2', esperado '$3'"; FALLAS=$((FALLAS + 1)); fi
}
todos_los_valores() {
    python3 -c '
import base64, glob, json, os, sys
for f in glob.glob(os.path.join(sys.argv[1], "*__*.json")):
    for v in json.load(open(f)).values():
        print(base64.b64decode(v).decode())' "$ALMACEN" | sort -u
}

echo "Prueba de crear-secretos.sh $CORRIDA"
echo
echo "== 1. Primera ejecución sin archivo: genera todo"
"$FASE/infra/secretos/crear-secretos.sh" "$TRABAJO/no-existe.env" > "$TRABAJO/salida1.txt" 2>&1
esperar "Termina bien" "$?" "0"
esperar "Crea los 11 Secrets (sin registro de imágenes)" "$(ls "$ALMACEN"/*__*.json | wc -l)" "11"
for rol in monolito inventario pagos; do
    esperar "$rol: la contraseña en aplicacion/$rol-bd es la del rol en datos/postgres-roles" \
        "$(leer aplicacion "$rol-bd" contrasena)" "$(leer datos postgres-roles "$rol")"
done
esperar "keycloak: plataforma/keycloak-bd coincide con datos/postgres-roles" \
    "$(leer plataforma keycloak-bd contrasena)" "$(leer datos postgres-roles keycloak)"
esperar "redis: el mismo valor en datos y en aplicacion" "$(leer aplicacion redis contrasena)" "$(leer datos redis contrasena)"
esperar "Usuarios por defecto" "$(leer datos postgres-admin usuario) $(leer aplicacion pagos-bd usuario)" "administrador pagos"
esperar "Contraseñas generadas distintas entre sí" \
    "$(for r in monolito inventario pagos keycloak; do leer datos postgres-roles $r; done | sort -u | wc -l)" "4"
esperar "Longitud de cada contraseña generada >= 24" \
    "$(for r in monolito inventario pagos keycloak; do leer datos postgres-roles $r; done | awk 'length($0) < 24' | wc -l)" "0"
cp -R "$ALMACEN" "$TRABAJO/foto1"

echo
echo "== 2. Segunda ejecución: no cambia nada"
"$FASE/infra/secretos/crear-secretos.sh" "$TRABAJO/no-existe.env" > "$TRABAJO/salida2.txt" 2>&1
esperar "Ningún Secret cambió" "$(diff -rq -x argumentos.log "$TRABAJO/foto1" "$ALMACEN" >/dev/null && echo igual || echo distinto)" "igual"
esperar "Informa que se conservan" "$(grep -c 'ya existe: se conserva' "$TRABAJO/salida2.txt")" "11"

echo
echo "== 3. Un Secret borrado se recrea con el valor vigente, no con uno nuevo"
anterior=$(leer aplicacion pagos-bd contrasena)
rm "$ALMACEN/aplicacion__pagos-bd.json"
"$FASE/infra/secretos/crear-secretos.sh" "$TRABAJO/no-existe.env" > /dev/null 2>&1
esperar "pagos-bd recreado con la contraseña del rol" "$(leer aplicacion pagos-bd contrasena)" "$anterior"

echo
echo "== 4. Rotación de una contraseña con --rotar"
printf 'CONTRASENA_BD_PAGOS=RotadaDePrueba0123456789\n' > "$TRABAJO/rotar.env"
chmod 600 "$TRABAJO/rotar.env"
monolito_antes=$(leer datos postgres-roles monolito)
"$FASE/infra/secretos/crear-secretos.sh" --rotar "$TRABAJO/rotar.env" > "$TRABAJO/salida4.txt" 2>&1
esperar "datos/postgres-roles.pagos rotada" "$(leer datos postgres-roles pagos)" "RotadaDePrueba0123456789"
esperar "aplicacion/pagos-bd rotada igual" "$(leer aplicacion pagos-bd contrasena)" "RotadaDePrueba0123456789"
esperar "Las demás se conservan" "$(leer datos postgres-roles monolito)" "$monolito_antes"

echo
echo "== 5. Credencial del registro de imágenes"
printf 'REGISTRO_USUARIO=usuario-prueba\nREGISTRO_TOKEN=TokenDePrueba987\n' > "$TRABAJO/registro.env"
chmod 600 "$TRABAJO/registro.env"
"$FASE/infra/secretos/crear-secretos.sh" "$TRABAJO/registro.env" > /dev/null 2>&1
esperar "registro-imagenes con el formato dockerconfigjson" \
    "$(leer aplicacion registro-imagenes .dockerconfigjson | python3 -c 'import json,sys,base64; a=json.load(sys.stdin)["auths"]["ghcr.io"]["auth"]; print(base64.b64decode(a).decode())')" \
    "usuario-prueba:TokenDePrueba987"

echo
echo "== 6. Ningún valor sale por la consola ni por los argumentos de kubectl"
fugas_salida=0; fugas_argumentos=0
while IFS= read -r valor; do
    [ ${#valor} -ge 8 ] || continue
    case "$valor" in administrador|monolito|inventario|pagos|keycloak) continue ;; esac
    if grep -qF -- "$valor" "$TRABAJO"/salida*.txt; then fugas_salida=$((fugas_salida + 1)); fi
    if grep -qF -- "$valor" "$ALMACEN/argumentos.log"; then fugas_argumentos=$((fugas_argumentos + 1)); fi
done < <(todos_los_valores)
esperar "Valores en la salida del script" "$fugas_salida" "0"
esperar "Valores en los argumentos de kubectl" "$fugas_argumentos" "0"
esperar "Valores en base64 en los argumentos de kubectl" \
    "$(todos_los_valores | while IFS= read -r v; do printf '%s' "$v" | base64 -w0; echo; done | grep -cF -f - "$ALMACEN/argumentos.log")" "0"

echo
if [ "$FALLAS" -eq 0 ]; then echo "RESULTADO: PASA"; echo "Evidencia: ${EVIDENCIA#"$FASE"/}"; exit 0; fi
echo "RESULTADO: FALLA ($FALLAS comprobaciones)"
exit 1
