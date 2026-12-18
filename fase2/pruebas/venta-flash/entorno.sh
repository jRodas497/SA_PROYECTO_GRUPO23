# shellcheck shell=bash
# Acceso al entorno de prueba, para los demás scripts de esta carpeta (se carga con source, no se ejecuta).
# ENTORNO=compose usa el docker-compose.yml de la fase; ENTORNO=cluster usa kubectl con el contexto actual.
# Las credenciales de PostgreSQL no salen de su contenedor: psql entra por el socket local del mismo pod.

ENTORNO=${ENTORNO:-compose}
export ENTORNO
# Las comillas simples son a propósito: las variables se expanden dentro del contenedor de PostgreSQL
# shellcheck disable=SC2016
PSQL='b=$1; shift; exec psql -X -A -t -q -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "${b:-$POSTGRES_DB}" "$@"'

no_se_puede() { echo "NO SE PUEDE EJECUTAR: $1" >&2; exit 2; }

# en_base BASE [opciones de psql]: corre el SQL de la entrada estándar y devuelve solo los valores
# en_kafka HERRAMIENTA [opciones]: corre una herramienta de Kafka dentro del broker, con poca memoria para no desplazarlo
case "$ENTORNO" in
compose)
    BASE_MONOLITO=${BASE_MONOLITO:-} BASE_INVENTARIO=${BASE_INVENTARIO:-} BASE_PAGOS=${BASE_PAGOS:-}
    en_base() { docker compose exec -T postgres sh -c "$PSQL" sh "$@"; }
    en_kafka() {
        local herramienta=$1; shift
        docker compose exec -T -e KAFKA_HEAP_OPTS=-Xmx128m kafka "/opt/kafka/bin/$herramienta" --bootstrap-server localhost:9092 "$@"
    }
    ;;
cluster)
    BASE_MONOLITO=${BASE_MONOLITO:-ticketera} BASE_INVENTARIO=${BASE_INVENTARIO:-inventario} BASE_PAGOS=${BASE_PAGOS:-pagos}
    en_base() { kubectl -n datos exec -i postgres-0 -- sh -c "$PSQL" sh "$@"; }
    en_kafka() {
        local herramienta=$1; shift
        kubectl -n plataforma exec "${POD_KAFKA:-ticketera-doble-0}" -- env KAFKA_HEAP_OPTS=-Xmx128m \
            "/opt/kafka/bin/$herramienta" --bootstrap-server localhost:9092 "$@"
    }
    ;;
*) no_se_puede "ENTORNO debe ser compose o cluster" ;;
esac
export BASE_MONOLITO BASE_INVENTARIO BASE_PAGOS

# lag_de_kafka muestra cuántos mensajes le faltan a cada grupo de consumidores
lag_de_kafka() { en_kafka kafka-consumer-groups.sh --describe --all-groups; }

# medir_conexion DIRECCION: mediana de abrir una conexión TCP, para saber cuánta latencia pone la red
medir_conexion() {
    python3 - "$1" <<'PY'
import socket, statistics, sys, time
servidor, puerto = sys.argv[1].rsplit(":", 1)
medidas = []
for _ in range(15):
    inicio = time.perf_counter()
    socket.create_connection((servidor, int(puerto)), 5).close()
    medidas.append((time.perf_counter() - inicio) * 1000)
print(f"{statistics.median(medidas):.1f} ms")
PY
}
