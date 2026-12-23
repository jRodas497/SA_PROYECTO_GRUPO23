#!/usr/bin/env bash
# Evidencia del ensayo de fallas en GCP (T15). Solo lee: no apaga VMs, no borra nada y no aplica cambios.
# Las fallas y el terraform apply los hace una persona, con los pasos de docs/plataforma-ensayo.md.
#
# Uso:
#   evidencia.sh abrir       <escenario>                    crea la carpeta del escenario y anota "inicio"
#   evidencia.sh marcar      <escenario> <evento> [nota]    anota la hora UTC de un evento: falla, deteccion, diagnostico, recuperacion
#   evidencia.sh foto        <escenario> <etiqueta>         nodos, pods, PostgreSQL, Kafka, certificados, Ingress y eventos
#   evidencia.sh certificado <escenario> <etiqueta> <host>  certificado que sirve el sitio y su estado en cert-manager
#   evidencia.sh plan        <escenario> <etiqueta>         terraform plan de produccion y si hay diferencias
#   evidencia.sh gcp         <escenario> <etiqueta>         estado de las VMs y reglas de firewall según GCP (gcloud list)
#   evidencia.sh sonda       <escenario> <url> [veces]      pide la URL cada SONDA_INTERVALO s (1) y anota código y tiempo;
#                                                           con /ticketera.v1.<Servicio>/<Método> llama como el navegador
#                                                           (gRPC-Web, sin token) y anota también el grpc-status
#   evidencia.sh resumen     <escenario>                    tiempos desde la falla y racha más larga de fallas de la sonda
# Carpeta: EVIDENCIAS/<AAAAMMDD>-<escenario>. EVIDENCIAS por defecto: docs/evidencias/plataforma.
# foto, certificado, plan y gcp tapan PROYECTO (obligatorio), los correos, los tokens y las IP públicas, salvo IP_BORDE.
# Variables: TF_DIR (infra/terraform/produccion), PREFIJO (t23), FECHA (hoy).
# Necesita python3, kubectl, terraform, gcloud, curl y openssl.
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
EVIDENCIAS=${EVIDENCIAS:-$DIR/../../docs/evidencias/plataforma}
TF_DIR=${TF_DIR:-$DIR/../terraform/produccion}
PREFIJO=${PREFIJO:-t23}
NOMBRE='^[a-z0-9][a-z0-9-]{0,40}$'

uso() {
    sed -n '5,16p' "$0" | sed 's/^# \{0,1\}//' >&2
    exit 2
}

nombre() {
    [[ ${2:-} =~ $NOMBRE ]] || { echo "$1 inválido: '${2:-}' (minúsculas, números y guiones)" >&2; exit 2; }
}

hora() { date -u +%Y-%m-%dT%H:%M:%SZ; }

# carpeta devuelve la carpeta de un escenario ya abierto, sin importar la fecha (el ensayo puede pasar de medianoche)
carpeta() {
    local c
    c=$(find "$EVIDENCIAS" -maxdepth 1 -type d -name "[0-9]*-$1" 2>/dev/null | sort | tail -n 1)
    [ -n "$c" ] || { echo "El escenario '$1' no existe: primero evidencia.sh abrir $1" >&2; exit 1; }
    printf '%s\n' "$c"
}

# nuevo_archivo falla si la etiqueta ya se usó: la evidencia no se sobrescribe
nuevo_archivo() {
    local f
    f="$(carpeta "$1")/$2.txt"
    [ ! -e "$f" ] || { echo "$f ya existe: use otra etiqueta" >&2; exit 1; }
    printf '%s\n' "$f"
}

exigir_proyecto() {
    [ -n "${PROYECTO:-}" ] || { echo "Falta PROYECTO: el id del proyecto de GCP, para taparlo en la evidencia" >&2; exit 1; }
}

# sanear tapa lo que no se publica: correos (antes que el proyecto: las cuentas de servicio lo llevan), el id del
# proyecto, tokens y toda IP fuera de las redes privadas, salvo la del borde (ya va en el dominio)
sanear() {
    python3 -I -c '
import ipaddress, re, sys
proyecto, ip_borde = sys.argv[1], sys.argv[2]
PRIVADAS = [ipaddress.ip_network(r) for r in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.0/8",
                                               "169.254.0.0/16", "0.0.0.0/8")]
def ip(m):
    t = m.group(0)
    try:
        d = ipaddress.ip_address(t)
    except ValueError:
        return t
    return t if t == ip_borde or any(d in r for r in PRIVADAS) else "<ip-publica>"
for linea in sys.stdin:
    linea = re.sub(r"[\w.+-]+@[\w-]+(\.[\w-]+)+", "<correo>", linea)
    linea = linea.replace(proyecto, "<proyecto>")
    linea = re.sub(r"(?i)\bbearer\s+\S+", "Bearer <token>", linea)
    linea = re.sub(r"(?<![\d.])\d{1,3}(\.\d{1,3}){3}(?![\d.])", ip, linea)
    sys.stdout.write(linea)
' "$PROYECTO" "${IP_BORDE:-}"
}

# correr muestra el comando y su salida; si falla, lo anota y sigue (con el control apagado el API no responde)
correr() {
    echo "\$ $*"
    local rc=0
    "$@" 2>&1 || rc=$?
    [ "$rc" -eq 0 ] || echo "(falló con código $rc)"
    echo
}

abrir() {
    nombre escenario "${1:-}"
    if find "$EVIDENCIAS" -maxdepth 1 -type d -name "[0-9]*-$1" 2>/dev/null | grep -q .; then
        echo "El escenario '$1' ya existe en $EVIDENCIAS: use otro nombre" >&2
        exit 1
    fi
    local c
    c="$EVIDENCIAS/${FECHA:-$(date +%Y%m%d)}-$1"
    mkdir -p "$c"
    printf 'hora_utc\tevento\tnota\n%s\tinicio\t\n' "$(hora)" > "$c/tiempos.tsv"
    echo "$c"
}

marcar() {
    nombre escenario "${1:-}"
    nombre evento "${2:-}"
    local c nota
    c=$(carpeta "$1")
    nota=$(printf '%s' "${3:-}" | tr '\t\n' '  ')
    printf '%s\t%s\t%s\n' "$(hora)" "$2" "$nota" | tee -a "$c/tiempos.tsv"
}

foto() {
    nombre escenario "${1:-}"
    nombre etiqueta "${2:-}"
    exigir_proyecto
    local f
    f=$(nuevo_archivo "$1" "$2")
    {
        echo "# Foto '$2' del escenario '$1', $(hora)"
        echo
        correr kubectl get nodes -o wide
        local nodo estado
        while read -r nodo estado _; do
            [ "$estado" = Ready ] || correr kubectl describe node "$nodo"
        done < <(kubectl get nodes --no-headers 2>/dev/null || true)
        correr kubectl get pods -A -o wide
        correr kubectl -n datos get cluster postgres
        correr kubectl -n datos get pods -L cnpg.io/instanceRole -o wide
        correr kubectl -n plataforma get kafka,kafkanodepool
        correr kubectl get certificate -A
        correr kubectl get ingress -A
        correr kubectl get events -A --sort-by=.lastTimestamp
    } | sanear > "$f"
    echo "$f"
}

certificado() {
    nombre escenario "${1:-}"
    nombre etiqueta "${2:-}"
    [[ ${3:-} =~ ^[a-z0-9.-]+$ ]] || { echo "host inválido: '${3:-}'" >&2; exit 2; }
    exigir_proyecto
    local f
    f=$(nuevo_archivo "$1" "$2")
    {
        echo "# Certificado '$2' del escenario '$1', $(hora)"
        echo
        echo "\$ openssl s_client -connect $3:443 -servername $3 | openssl x509 -noout -subject -issuer -serial -dates -ext subjectAltName"
        local pem
        pem=$(openssl s_client -connect "$3:443" -servername "$3" </dev/null 2>/dev/null || true)
        printf '%s\n' "$pem" | openssl x509 -noout -subject -issuer -serial -dates -ext subjectAltName 2>&1 \
            || echo "(falló: el sitio no entregó un certificado legible)"
        echo
        correr kubectl -n borde get certificate ticketera-tls -o wide
        correr kubectl -n borde describe certificate ticketera-tls
    } | sanear > "$f"
    echo "$f"
}

plan() {
    nombre escenario "${1:-}"
    nombre etiqueta "${2:-}"
    exigir_proyecto
    local f rc=0 salida resultado
    f=$(nuevo_archivo "$1" "$2")
    salida=$(terraform -chdir="$TF_DIR" plan -no-color -input=false -detailed-exitcode 2>&1) || rc=$?
    case $rc in
        0) resultado="sin cambios" ;;
        2) resultado="hay diferencias con el código" ;;
        *) resultado="terraform plan falló (código $rc)" ;;
    esac
    {
        echo "# terraform plan '$2' del escenario '$1', $(hora)"
        echo
        printf '%s\n\n' "$salida"
        echo "Resultado: $resultado"
    } | sanear > "$f"
    echo "$f: $resultado"
    [ "$rc" -eq 0 ] || [ "$rc" -eq 2 ] || exit 1
}

# gcp guarda lo que ve Google: una VM apagada (TERMINATED) y las reglas de firewall, incluidas las creadas a mano,
# que terraform plan no muestra porque no están en su estado
gcp() {
    nombre escenario "${1:-}"
    nombre etiqueta "${2:-}"
    exigir_proyecto
    local f
    f=$(nuevo_archivo "$1" "$2")
    {
        echo "# GCP '$2' del escenario '$1', $(hora)"
        echo
        correr gcloud compute instances list --project "$PROYECTO" --filter="name ~ ^$PREFIJO-" \
            --format="table(name,zone.basename(),machineType.basename(),status)"
        correr gcloud compute firewall-rules list --project "$PROYECTO" --filter="network ~ /$PREFIJO-red\$" \
            --format="table(name,direction,sourceRanges.list():label=ORIGEN,targetTags.list():label=DESTINO,allowed[].map().firewall_rule().list():label=PERMITE)"
    } | sanear > "$f"
    echo "$f"
}

# estado_grpc lee el grpc-status de una respuesta gRPC-Web: en las cabeceras si no hubo datos (errores, respuestas
# de Envoy), o en el marco de trailers al final del cuerpo si los hubo. Sin estado devuelve "-"
estado_grpc() {
    local g
    g=$(tr -d '\r' < "$1/cabeceras" | sed -n 's/^grpc-status: *//Ip' | tail -n 1)
    [ -n "$g" ] || g=$(LC_ALL=C grep -a -o 'grpc-status: *[0-9]*' "$1/cuerpo" | tail -n 1 | sed 's/.*: *//')
    printf '%s\n' "${g:--}"
}

sonda() {
    nombre escenario "${1:-}"
    [[ ${2:-} =~ ^https?://[A-Za-z0-9.:/_-]+$ ]] || { echo "url inválida: '${2:-}'" >&2; exit 2; }
    [[ ${3:-0} =~ ^[0-9]+$ ]] || { echo "veces inválido: '${3:-}'" >&2; exit 2; }
    local c archivo veces=${3:-0} i=0 r g grpc=no
    c=$(carpeta "$1")
    archivo="$c/sonda.tsv"
    [[ $2 =~ /ticketera\.v1\.[A-Za-z]+Service/[A-Za-z]+$ ]] && grpc=si
    # Global, no local: la trampa corre al salir del script, cuando la función ya terminó
    TMP_SONDA=$(mktemp -d)
    trap 'rm -rf -- "$TMP_SONDA"' EXIT
    # Varias sondas comparten el archivo: la cabecera se escribe solo si el archivo no existe (noclobber)
    (set -C; printf 'hora_utc\turl\tcodigo\tsegundos\tgrpc\n' > "$archivo") 2>/dev/null || true
    while [ "$veces" -eq 0 ] || [ "$i" -lt "$veces" ]; do
        if [ "$grpc" = si ]; then
            : > "$TMP_SONDA/cabeceras"
            : > "$TMP_SONDA/cuerpo"
            # Un mensaje vacío de gRPC-Web: 1 byte de banderas y 4 de largo
            r=$(printf '\0\0\0\0\0' | curl -s -X POST -H 'content-type: application/grpc-web+proto' -H 'x-grpc-web: 1' \
                --data-binary @- -D "$TMP_SONDA/cabeceras" -o "$TMP_SONDA/cuerpo" -w '%{http_code} %{time_total}' --max-time 3 "$2" \
                || true)
            g=$(estado_grpc "$TMP_SONDA")
        else
            r=$(curl -s -o /dev/null -w '%{http_code} %{time_total}' --max-time 3 "$2" || true)
            g=-
        fi
        printf '%s\t%s\t%s\t%s\t%s\n' "$(hora)" "$2" "${r% *}" "${r#* }" "$g" | tee -a "$archivo"
        i=$((i + 1))
        sleep "${SONDA_INTERVALO:-1}"
    done
}

resumen() {
    nombre escenario "${1:-}"
    local c
    c=$(carpeta "$1")
    python3 -I - "$1" "$c" <<'FIN' | tee "$c/resumen.md"
import csv, datetime, pathlib, re, sys
escenario, carpeta = sys.argv[1], pathlib.Path(sys.argv[2])
# En gRPC-Web cuenta como respuesta lo que contestó el servicio: 0, 7 (sin permiso) o 16 (sin token).
# UNAVAILABLE (14) es Envoy sin a quién mandar la llamada
GRPC_RESPONDE = {"0", "7", "16"}
def responde(f):
    if re.search(r"/ticketera\.v1\.[A-Za-z]+Service/[A-Za-z]+$", f["url"]):
        return f["codigo"] == "200" and (f.get("grpc") or "-") in GRPC_RESPONDE
    return 200 <= int(f["codigo"]) < 300
def hora(t):
    return datetime.datetime.strptime(t, "%Y-%m-%dT%H:%M:%SZ")
def filas(nombre):
    p = carpeta / nombre
    return list(csv.DictReader(p.open(), delimiter="\t")) if p.exists() else []

print(f"# Resumen: {escenario}\n")
eventos = filas("tiempos.tsv")
falla = next((hora(e["hora_utc"]) for e in eventos if e["evento"] == "falla"), None)
print("| Evento | Hora (UTC) | Desde la falla | Nota |")
print("|---|---|---|---|")
for e in eventos:
    t = hora(e["hora_utc"])
    desde = f"{int((t - falla).total_seconds())} s" if falla and t >= falla else "—"
    print(f"| {e['evento']} | {e['hora_utc']} | {desde} | {e.get('nota') or ''} |")
if falla is None:
    print("\nSin evento falla: no hay tiempos que medir.")

print("\n## Sonda\n")
sonda = filas("sonda.tsv")
if not sonda:
    print("Sin sonda.")
else:
    print("| URL | Pedidos | Fallas | Racha más larga de fallas |")
    print("|---|---|---|---|")
    for url in dict.fromkeys(f["url"] for f in sonda):
        mias = [f for f in sonda if f["url"] == url]
        mala = [not responde(f) for f in mias]
        mejor, inicio = (0, None, None), None
        for i, m in enumerate(mala + [False]):
            if m and inicio is None:
                inicio = i
            elif not m and inicio is not None:
                if i - inicio > mejor[0]:
                    mejor = (i - inicio, mias[inicio]["hora_utc"], mias[i - 1]["hora_utc"])
                inicio = None
        racha = f"{mejor[0]} seguidos, de {mejor[1]} a {mejor[2]}" if mejor[0] else "ninguna"
        print(f"| {url} | {len(mias)} | {sum(mala)} | {racha} |")
FIN
}

[ $# -ge 1 ] || uso
accion=$1
shift
case $accion in
    abrir | marcar | foto | certificado | plan | gcp | sonda | resumen) "$accion" "$@" ;;
    *) uso ;;
esac
