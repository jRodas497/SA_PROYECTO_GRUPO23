#!/usr/bin/env bash
# Respaldo del Secret del certificado del sitio (T14). Plan B para la falla "Secret del certificado borrado".
#
# Si se borra el Secret, cert-manager pide otro certificado a Let's Encrypt en uno o dos minutos y no hace falta
# este script. Sirve cuando Let's Encrypt no puede emitir: límite de emisión alcanzado (5 por conjunto de nombres,
# luego 1 cada 34 horas), reto HTTP-01 que no llega o servicio caído. Restaurar no gasta emisiones.
#
# Uso:
#   respaldo-tls.sh guardar   [archivo]   copia el Secret a un archivo local (0600) en una carpeta 0700
#   respaldo-tls.sh restaurar [archivo]   lo vuelve a crear en el clúster con server-side apply
# Archivo por defecto: respaldo/<secreto>.json junto a este script (en .gitignore: lleva la llave privada).
# Variables: TLS_NAMESPACE (borde) y TLS_SECRETO (ticketera-tls). Necesita kubectl y python3.
set -euo pipefail

NS=${TLS_NAMESPACE:-borde}
SECRETO=${TLS_SECRETO:-ticketera-tls}
DIR=$(cd "$(dirname "$0")" && pwd)
ARCHIVO=${2:-$DIR/respaldo/$SECRETO.json}

uso() {
    sed -n '8,12p' "$0" | sed 's/^# \{0,1\}//' >&2
    exit 2
}

# Lee un Secret en JSON por la entrada y escribe solo lo que hace falta para volver a crearlo.
# Las anotaciones de cert-manager (emisor, nombres) se conservan: si faltaran, cert-manager pediría otro certificado.
filtrar() {
    python3 -I -c '
import json, sys
s = json.load(sys.stdin)
datos = s.get("data") or {}
if s.get("kind") != "Secret" or s.get("type") != "kubernetes.io/tls" or not datos.get("tls.crt") or not datos.get("tls.key"):
    sys.exit("No es un Secret de tipo kubernetes.io/tls con tls.crt y tls.key")
m = s["metadata"]
limpio = {"apiVersion": "v1", "kind": "Secret", "type": "kubernetes.io/tls",
          "metadata": {"name": m["name"], "namespace": m["namespace"],
                       "labels": m.get("labels") or {}, "annotations": m.get("annotations") or {}},
          "data": datos}
json.dump(limpio, sys.stdout, indent=2)
print()
'
}

# Vencimiento del certificado guardado, si hay openssl; nunca se muestra la llave
vence() {
    command -v openssl >/dev/null || return 0
    python3 -I -c 'import base64, json, sys; sys.stdout.write(base64.b64decode(json.load(open(sys.argv[1]))["data"]["tls.crt"]).decode())' "$1" \
        | openssl x509 -noout -enddate 2>/dev/null | sed 's/^notAfter=/vence: /' || true
}

case "${1:-}" in
    guardar)
        ACTUAL=$(kubectl get secret "$SECRETO" -n "$NS" -o json)
        CARPETA=$(dirname "$ARCHIVO")
        mkdir -p "$CARPETA"
        chmod 700 "$CARPETA"
        # mktemp crea el archivo con permisos 0600: la llave no queda legible ni un instante
        TEMPORAL=$(mktemp "$CARPETA/.respaldo.XXXXXX")
        trap 'rm -f "$TEMPORAL"' EXIT
        printf '%s\n' "$ACTUAL" | filtrar > "$TEMPORAL"
        mv "$TEMPORAL" "$ARCHIVO"
        trap - EXIT
        echo "Respaldo de $NS/$SECRETO en $ARCHIVO"
        vence "$ARCHIVO"
        ;;
    restaurar)
        [ -f "$ARCHIVO" ] || { echo "No existe el respaldo $ARCHIVO" >&2; exit 1; }
        LIMPIO=$(filtrar < "$ARCHIVO")
        vence "$ARCHIVO"
        # Server-side apply: crea el Secret o reemplaza lo que haya escrito cert-manager mientras tanto
        printf '%s\n' "$LIMPIO" | kubectl apply --server-side --force-conflicts --field-manager=respaldo-tls -f -
        echo "Si cert-manager estaba pidiendo otro certificado, revise: kubectl -n $NS get certificate,certificaterequest"
        ;;
    *)
        uso
        ;;
esac
