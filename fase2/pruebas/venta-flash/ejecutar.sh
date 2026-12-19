#!/usr/bin/env bash
# Venta flash con su evidencia: crea un evento de 1,000 asientos, prepara compradores, lanza k6, espera a que terminen
# las compras, corre las auditorías de cero sobreventa y arma el reporte. Solo en un entorno de prueba autorizado.
#
# Uso en el clúster:  ENTORNO=cluster GRPC_DIRECCION=<IP del nodo>:30090 ORIGEN="VM aparte, misma red" pruebas/venta-flash/ejecutar.sh
# Uso con Compose:    pruebas/venta-flash/ejecutar.sh
# Variables opcionales: VUS, SUBIDA_S, SOSTENIDO_S, COMPRADORES, PAUSA_MEDIA_S, PROPORCION_MAPA,
#   PROPORCION_PALCO, INTENTOS_COMPRA, BASE_INVENTARIO, BASE_PAGOS, IMAGEN_K6, EVIDENCIA. En el clúster las credenciales salen de los Secrets; en Compose, del .env de la fase.
# Códigos de salida: 0 pasa, 1 falla, 2 no se puede ejecutar.
set -euo pipefail

AQUI=$(cd "$(dirname "$0")" && pwd)
FASE=$(cd "$AQUI/../.." && pwd)
CORRIDA="flash-$(date -u +%Y%m%dT%H%M%SZ)"
export CORRIDA
export VUS=${VUS:-500} SUBIDA_S=${SUBIDA_S:-30} SOSTENIDO_S=${SOSTENIDO_S:-120} BAJADA_S=10
# Objetivos fijados en el ADR-012 antes de la corrida oficial; no se ajustan después de ver un resultado
export OBJETIVO_P95_MS=${OBJETIVO_P95_MS:-250} OBJETIVO_P95_LOGRADAS_MS=${OBJETIVO_P95_LOGRADAS_MS:-1000}
export PAUSA_MEDIA_S=${PAUSA_MEDIA_S:-0.5} PROPORCION_MAPA=${PROPORCION_MAPA:-0.1} PROPORCION_PALCO=${PROPORCION_PALCO:-0.3}
export INTENTOS_COMPRA=${INTENTOS_COMPRA:-6}
COMPRADORES=${COMPRADORES:-50}
IMAGEN_K6=${IMAGEN_K6:-grafana/k6:2.4.0}
EVIDENCIA=${EVIDENCIA:-$FASE/docs/evidencias/venta-flash/$CORRIDA}
cd "$FASE"
# shellcheck source=entorno.sh
source "$AQUI/entorno.sh"

if [ "$ENTORNO" = cluster ]; then
    [ -n "${GRPC_DIRECCION:-}" ] || no_se_puede "falta GRPC_DIRECCION, por ejemplo 10.0.0.4:30090"
    [ -n "${ORIGEN:-}" ] || no_se_puede "falta ORIGEN: desde dónde sale la carga cambia la latencia medida"
    # Si quedaron réplicas de una corrida anterior no se podría ver al HPA escalar
    replicas=$(kubectl -n aplicacion get hpa inventario -o 'jsonpath={.spec.minReplicas} {.status.currentReplicas}')
    [ "${replicas% *}" = "${replicas#* }" ] || no_se_puede "Inventario no está en su mínimo de réplicas (mínimo y actuales: $replicas); espere unos 5 minutos"
fi
export GRPC_DIRECCION=${GRPC_DIRECCION:-127.0.0.1:19090}
ORIGEN=${ORIGEN:-la misma máquina que el entorno}
secreto() { kubectl -n plataforma get secret "$1" -o "jsonpath={.data.$2}" | base64 -d; }

PRIVADO=$(mktemp -d)
SEGUNDO_PLANO=()
limpiar() {
    for p in "${SEGUNDO_PLANO[@]}"; do kill "$p" 2>/dev/null || true; done
    rm -rf "$PRIVADO"
}
trap limpiar EXIT

# 1. Evento propio de la corrida
EVENTO_ID=$(python3 -c 'import uuid; print(uuid.uuid4())')
export EVENTO_ID
en_base "$BASE_MONOLITO" -v evento="$EVENTO_ID" -v corrida="$CORRIDA" <"$AQUI/crear_evento_catalogo.sql" \
    || no_se_puede "no se pudo crear el evento en Catálogo"
en_base "$BASE_INVENTARIO" -v evento="$EVENTO_ID" <"$AQUI/crear_evento_inventario.sql" \
    || no_se_puede "no se pudieron crear los asientos en Inventario"
CAPACIDAD=$(en_base "$BASE_INVENTARIO" <<<"SELECT count(*) FROM inventario.asientos_evento WHERE evento_id = '$EVENTO_ID' AND estado = 'DISPONIBLE'")
[ "$CAPACIDAD" = 1000 ] || no_se_puede "el evento quedó con $CAPACIDAD asientos y no con 1000: ¿Inventario está sembrado?"

# 2. Compradores con un token que dure toda la prueba
if [ "$ENTORNO" = cluster ]; then
    kubectl -n plataforma port-forward svc/keycloak 28180:8080 >/dev/null 2>&1 &
    SEGUNDO_PLANO+=($!)
    KEYCLOAK_HOSTNAME=$(kubectl -n plataforma get configmap keycloak-publico -o 'jsonpath={.data.KC_HOSTNAME}')
    KEYCLOAK_ADMIN_USUARIO=$(secreto keycloak-admin usuario)
    KEYCLOAK_ADMIN_CONTRASENA=$(secreto keycloak-admin contrasena)
    KEYCLOAK_CONTRASENA_USUARIOS_PRUEBA=$(secreto keycloak-usuarios-prueba contrasena)
    export KEYCLOAK_HOSTNAME KEYCLOAK_ADMIN_USUARIO KEYCLOAK_ADMIN_CONTRASENA KEYCLOAK_CONTRASENA_USUARIOS_PRUEBA
    export KEYCLOAK_ADMIN_URL=http://127.0.0.1:28180
    sleep 3
fi
"$AQUI/identidades.py" --cantidad "$COMPRADORES" --guardar "$PRIVADO/identidades.json" | tee "$PRIVADO/identidades.txt" \
    || no_se_puede "no se pudieron preparar los compradores"
vigencia=$(awk '/^vigencia/ {print $2}' "$PRIVADO/identidades.txt")
necesaria=$((SUBIDA_S + SOSTENIDO_S + BAJADA_S + 60))
[ "$vigencia" -ge "$necesaria" ] || no_se_puede "los tokens vencen en $vigencia s y la prueba necesita $necesaria s"

mkdir -p "$EVIDENCIA"
{
    echo "corrida: $CORRIDA"
    echo "entorno: $ENTORNO"
    echo "commit: $(git rev-parse --short=12 HEAD)$([ -z "$(git status --porcelain -- . ':!docs/evidencias')" ] || echo ' con cambios sin commit')"
    echo "carga: $VUS usuarios virtuales, subida de $SUBIDA_S s, venta abierta $SOSTENIDO_S s"
    echo "mezcla: pausa media $PAUSA_MEDIA_S s, $PROPORCION_MAPA de las acciones miran el mapa, $PROPORCION_PALCO de las reservas van al palco, CrearOrden se intenta hasta $INTENTOS_COMPRA veces"
    echo "compradores: $COMPRADORES identidades de Keycloak, cada una con su token"
    echo "evento: $EVENTO_ID, $CAPACIDAD asientos"
    echo "objetivo: p95 de ReservarAsiento menor que $OBJETIVO_P95_MS ms en las respuestas válidas y que $OBJETIVO_P95_LOGRADAS_MS ms en las logradas (ADR-012)"
    echo "herramienta: $IMAGEN_K6"
    echo "origen de la carga: $ORIGEN"
    echo "conexión TCP desde el origen: $(medir_conexion "$GRPC_DIRECCION")"
    if [ "$ENTORNO" = cluster ]; then
        kubectl -n aplicacion get deploy -o 'jsonpath={range .items[*]}imagen de {.metadata.name}: {.spec.template.spec.containers[0].image}{"\n"}{end}'
    fi
} | tee "$EVIDENCIA/parametros.txt"

# 3. Muestras de ventas y réplicas durante toda la prueba
"$AQUI/muestrear.sh" "$EVIDENCIA/muestras.csv" 2>"$PRIVADO/muestrear.txt" &
SEGUNDO_PLANO+=($!)
lag_de_kafka >"$EVIDENCIA/kafka-antes.txt" 2>&1 || true
(sleep $((SUBIDA_S + SOSTENIDO_S)); lag_de_kafka >"$EVIDENCIA/kafka-al-cerrar.txt" 2>&1 || true) &
SEGUNDO_PLANO+=($!)

# 4. Carga. Los tokens llegan por un archivo montado, nunca por argumentos ni a la evidencia
codigo_k6=0
IDENTIDADES=/privado/identidades.json RESUMEN=/salida/k6.json \
docker run --rm --network host -u "$(id -u):$(id -g)" \
    -e GRPC_DIRECCION -e EVENTO_ID -e CORRIDA -e VUS -e SUBIDA_S -e SOSTENIDO_S -e BAJADA_S -e OBJETIVO_P95_MS \
    -e OBJETIVO_P95_LOGRADAS_MS -e PAUSA_MEDIA_S -e IDENTIDADES -e RESUMEN -e PROPORCION_MAPA -e PROPORCION_PALCO -e INTENTOS_COMPRA \
    -v "$FASE/proto:/proto:ro" -v "$AQUI:/prueba:ro" -v "$PRIVADO:/privado:ro" -v "$EVIDENCIA:/salida" \
    "$IMAGEN_K6" run --quiet --no-color /prueba/venta_flash.k6.js >"$EVIDENCIA/k6-errores.txt" 2>&1 || codigo_k6=$?
# 99 es "no se cumplió un umbral": de eso se ocupa el reporte. Cualquier otro código es una corrida rota
[ "$codigo_k6" = 0 ] || [ "$codigo_k6" = 99 ] || { tail -5 "$EVIDENCIA/k6-errores.txt"; no_se_puede "k6 terminó con $codigo_k6"; }
[ ! -s "$PRIVADO/muestrear.txt" ] || { echo "AVISO: el muestreo tuvo errores:"; tail -3 "$PRIVADO/muestrear.txt"; } >&2

# 5. La auditoría solo vale sin compras a medio camino
for _ in $(seq 60); do
    [ "$("$AQUI/auditar.sh" en-curso)" = 0 ] && break
    sleep 2
done
sleep 6
lag_de_kafka >"$EVIDENCIA/kafka-despues.txt" 2>&1 || true
"$AQUI/auditar.sh" >"$EVIDENCIA/base_de_datos.txt"
if [ "$ENTORNO" = cluster ]; then
    kubectl -n aplicacion describe hpa inventario >"$EVIDENCIA/hpa.txt" 2>&1 || true
fi

echo
"$AQUI/reporte.py" "$EVIDENCIA" | tee "$EVIDENCIA/resultado.txt"
