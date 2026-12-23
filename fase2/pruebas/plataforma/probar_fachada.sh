#!/usr/bin/env bash
# Prueba local de la fachada (T22) con el chart real y dos backends simulados, sin Kubernetes.
# Renderiza charts/fachada con Helm, arranca Envoy como en el pod (usuario 65532, raíz de solo lectura)
# y comprueba: ruteo por método, corte y rollback de un método, métodos no publicados,
# administración no expuesta y rechazo por backpressure.
# Uso: pruebas/plataforma/probar_fachada.sh        Requiere Docker, curl con HTTP/2 y python3 con PyYAML.
# Códigos de salida: 0 pasa, 1 falla, 2 no se puede ejecutar.
set -euo pipefail

FASE=$(cd "$(dirname "$0")/../.." && pwd)
IMAGEN_HELM=${IMAGEN_HELM:-alpine/helm:4.3.3}
IMAGEN_ENVOY=${IMAGEN_ENVOY:-envoyproxy/envoy:distroless-v1.40.2}
PUERTO=${PUERTO:-18090}
PUERTO_METRICAS=${PUERTO_METRICAS:-18092}
CORRIDA="fachada-$(date -u +%Y%m%dT%H%M%SZ)"
EVIDENCIA=${EVIDENCIA:-$FASE/docs/evidencias/plataforma/$CORRIDA.txt}
RED="ticketera-fachada-$$"
TRABAJO=$(mktemp -d)
FALLAS=0

command -v docker >/dev/null || { echo "NO SE PUEDE EJECUTAR: falta docker" >&2; exit 2; }
[[ "$(curl --version)" == *HTTP2* ]] || { echo "NO SE PUEDE EJECUTAR: curl sin HTTP/2" >&2; exit 2; }
python3 -c "import yaml" 2>/dev/null || { echo "NO SE PUEDE EJECUTAR: falta PyYAML" >&2; exit 2; }

mkdir -p "$(dirname "$EVIDENCIA")"
exec > >(tee "$EVIDENCIA") 2>&1

limpiar() {
    docker rm -f fachada-prueba-$$ stub-monolito-$$ stub-inventario-$$ >/dev/null 2>&1 || true
    docker network rm "$RED" >/dev/null 2>&1 || true
    rm -rf "$TRABAJO"
}
trap limpiar EXIT

helm() {
    docker run --rm -u "$(id -u):$(id -g)" -e HELM_CACHE_HOME=/tmp/c -e HELM_CONFIG_HOME=/tmp/c -e HELM_DATA_HOME=/tmp/c \
        -v "$FASE/charts:/charts" -w /charts "$IMAGEN_HELM" "$@"
}

# renderizar extrae envoy.yaml del ConfigMap que genera el chart, con los --set recibidos
renderizar() {
    helm template fachada fachada -n plataforma \
        --set destinos.monolito.direccion=stub-monolito-$$ \
        --set destinos.inventario.direccion=stub-inventario-$$ \
        --set verificacionSalud.habilitada=false "$@" \
    | python3 -c '
import sys, yaml
for d in yaml.safe_load_all(sys.stdin):
    if d and d["kind"] == "ConfigMap" and d["metadata"]["name"].endswith("-envoy"):
        sys.stdout.write(d["data"]["envoy.yaml"])
' > "$TRABAJO/envoy.yaml"
}

# backend_simulado arranca un Envoy que responde OK en gRPC a cualquier método y se identifica en x-backend.
# Con la cabecera x-envoy-fault-delay-request demora la respuesta, para probar el backpressure
backend_simulado() {
    local nombre=$1
    cat > "$TRABAJO/$nombre.yaml" <<EOF
static_resources:
  listeners:
    - name: grpc
      address: { socket_address: { address: 0.0.0.0, port_value: 9090 } }
      filter_chains:
        - filters:
            - name: envoy.filters.network.http_connection_manager
              typed_config:
                "@type": type.googleapis.com/envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager
                stat_prefix: stub
                codec_type: AUTO
                route_config:
                  virtual_hosts:
                    - name: todo
                      domains: ["*"]
                      routes:
                        - match: { prefix: / }
                          direct_response: { status: 200 }
                          response_headers_to_add:
                            - header: { key: x-backend, value: $nombre }
                            - header: { key: content-type, value: application/grpc }
                            - header: { key: grpc-status, value: "0" }
                http_filters:
                  - name: envoy.filters.http.fault
                    typed_config:
                      "@type": type.googleapis.com/envoy.extensions.filters.http.fault.v3.HTTPFault
                      max_active_faults: 1000
                      delay:
                        header_delay: {}
                        percentage: { numerator: 100 }
                  - name: envoy.filters.http.router
                    typed_config:
                      "@type": type.googleapis.com/envoy.extensions.filters.http.router.v3.Router
EOF
    docker run -d --name "stub-$nombre-$$" --network "$RED" --network-alias "stub-$nombre-$$" \
        -v "$TRABAJO/$nombre.yaml:/etc/envoy/envoy.yaml:ro" "$IMAGEN_ENVOY" >/dev/null
}

# arrancar_fachada levanta Envoy con la configuración renderizada y las restricciones del pod
arrancar_fachada() {
    docker rm -f fachada-prueba-$$ >/dev/null 2>&1 || true
    docker run -d --name fachada-prueba-$$ --network "$RED" \
        --user 65532:65532 --read-only --tmpfs /tmp --cap-drop ALL --security-opt no-new-privileges \
        -p "127.0.0.1:$PUERTO:8080" -p "127.0.0.1:$PUERTO_METRICAS:9902" \
        -v "$TRABAJO/envoy.yaml:/etc/envoy/envoy.yaml:ro" \
        "$IMAGEN_ENVOY" --config-path /etc/envoy/envoy.yaml --drain-time-s 5 --log-level warn >/dev/null
    for _ in $(seq 1 40); do
        if curl -sf "http://127.0.0.1:$PUERTO_METRICAS/ready" >/dev/null 2>&1; then return 0; fi
        sleep 0.25
    done
    echo "La fachada no quedó lista"; docker logs fachada-prueba-$$ | tail -20; exit 1
}

# llamar hace una llamada gRPC vacía por HTTP/2 y devuelve "<código HTTP> <x-backend> <grpc-status>".
# Envoy responde los errores propios de gRPC con HTTP 200 y el código en grpc-status
llamar() {
    local metodo=$1; shift
    curl -s --http2-prior-knowledge -X POST "$@" \
        -H 'content-type: application/grpc' -H 'te: trailers' --data-binary '' \
        -D "$TRABAJO/cabeceras" -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PUERTO$metodo" > "$TRABAJO/codigo" || true
    local backend grpc
    backend=$(grep -i '^x-backend:' "$TRABAJO/cabeceras" | awk '{print $2}' | tr -d '\r')
    grpc=$(grep -i '^grpc-status:' "$TRABAJO/cabeceras" | awk '{print $2}' | tr -d '\r')
    echo "$(cat "$TRABAJO/codigo") ${backend:--} ${grpc:--}"
}

# llamar_web hace la misma llamada como un navegador: gRPC-Web por HTTP/1.1, con un mensaje vacío de 5 bytes.
# Devuelve además el content-type, que debe volver como gRPC-Web para que el cliente lo entienda
llamar_web() {
    printf '\0\0\0\0\0' | curl -s --http1.1 -X POST -H 'content-type: application/grpc-web+proto' -H 'x-grpc-web: 1' \
        --data-binary @- -D "$TRABAJO/cabeceras" -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PUERTO$1" \
        > "$TRABAJO/codigo" || true
    local backend grpc tipo
    backend=$(grep -i '^x-backend:' "$TRABAJO/cabeceras" | awk '{print $2}' | tr -d '\r')
    grpc=$(grep -i '^grpc-status:' "$TRABAJO/cabeceras" | awk '{print $2}' | tr -d '\r')
    tipo=$(grep -i '^content-type:' "$TRABAJO/cabeceras" | awk '{print $2}' | tr -d '\r')
    echo "$(cat "$TRABAJO/codigo") ${backend:--} ${grpc:--} ${tipo:--}"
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

echo "Prueba de la fachada $CORRIDA"
echo "Commit: $(git -C "$FASE" rev-parse --short=12 HEAD 2>/dev/null || echo desconocido) (más cambios sin commit, si los hay)"
echo "Imágenes: $IMAGEN_HELM, $IMAGEN_ENVOY"
echo

helm dependency build fachada >/dev/null
docker network create "$RED" >/dev/null
backend_simulado monolito
backend_simulado inventario

echo "== 1. Estado inicial: todo al monolito"
renderizar
arrancar_fachada
esperar "ListarEventos va al monolito" "$(llamar /ticketera.v1.CatalogoService/ListarEventos)" "200 monolito 0"
esperar "ReservarAsiento va al monolito" "$(llamar /ticketera.v1.InventarioService/ReservarAsiento)" "200 monolito 0"
esperar "CrearOrden va al monolito" "$(llamar /ticketera.v1.OrdenesService/CrearOrden)" "200 monolito 0"
esperar "Health/Check va al monolito" "$(llamar /grpc.health.v1.Health/Check)" "200 monolito 0"
# Sin ruta, Envoy responde él mismo con grpc-status 12 (UNIMPLEMENTED) y la llamada no llega a ningún backend
esperar "PagosService no se publica" "$(llamar /ticketera.v1.PagosService/CobrarOrden)" "200 - 12"
esperar "Un método inexistente no se publica" "$(llamar /ticketera.v1.InventarioService/Inventado)" "200 - 12"
esperar "Una petición GET no es gRPC y no tiene ruta" \
    "$(curl -s --http2-prior-knowledge -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PUERTO/ticketera.v1.CatalogoService/ListarEventos")" "404"

echo
echo "== 2. Corte: los dos métodos de Inventario pasan al servicio extraído"
renderizar --set rutas.reservarAsiento.destino=inventario --set rutas.obtenerDisponibilidad.destino=inventario
arrancar_fachada
esperar "ReservarAsiento va a inventario" "$(llamar /ticketera.v1.InventarioService/ReservarAsiento)" "200 inventario 0"
esperar "ObtenerDisponibilidad va a inventario" "$(llamar /ticketera.v1.InventarioService/ObtenerDisponibilidad)" "200 inventario 0"
esperar "ListarEventos sigue en el monolito" "$(llamar /ticketera.v1.CatalogoService/ListarEventos)" "200 monolito 0"
esperar "CrearOrden sigue en el monolito" "$(llamar /ticketera.v1.OrdenesService/CrearOrden)" "200 monolito 0"

echo
echo "== 3. Rollback del ruteo: valores por defecto otra vez"
renderizar
arrancar_fachada
esperar "ReservarAsiento vuelve al monolito" "$(llamar /ticketera.v1.InventarioService/ReservarAsiento)" "200 monolito 0"

echo
echo "== 4. Listener de métricas: solo /ready y /stats/prometheus"
esperar "/ready responde" "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PUERTO_METRICAS/ready")" "200"
esperar "/stats/prometheus tiene contadores por destino" \
    "$(curl -s "http://127.0.0.1:$PUERTO_METRICAS/stats/prometheus" | grep -c '^envoy_cluster_upstream_rq_total{envoy_cluster_name="monolito"}' || true)" "1"
esperar "/quitquitquit no está expuesto" "$(curl -s -o /dev/null -w '%{http_code}' -X POST "http://127.0.0.1:$PUERTO_METRICAS/quitquitquit")" "404"
esperar "/config_dump no está expuesto" "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PUERTO_METRICAS/config_dump")" "404"

echo
echo "== 5. Backpressure: con 2 llamadas simultáneas como máximo, el exceso se rechaza al instante"
renderizar --set limites.maxPeticiones=2 --set limites.maxPendientes=1
arrancar_fachada
# Cada llamada pide al backend simulado que tarde 1.5 s; las que no caben deben volver sin esperar
for i in $(seq 1 8); do
    ( curl -s --http2-prior-knowledge -X POST -H 'content-type: application/grpc' -H 'te: trailers' \
        -H 'x-envoy-fault-delay-request: 1500' --data-binary '' -D "$TRABAJO/rafaga-$i.cab" -o /dev/null \
        -w '%{time_total}' "http://127.0.0.1:$PUERTO/ticketera.v1.InventarioService/ReservarAsiento" > "$TRABAJO/rafaga-$i" ) &
done
wait
for i in $(seq 1 8); do
    grpc=$(grep -i '^grpc-status:' "$TRABAJO/rafaga-$i.cab" | awk '{print $2}' | tr -d '\r')
    echo "${grpc:--} $(cat "$TRABAJO/rafaga-$i")"
done | sort > "$TRABAJO/rafaga"
sed 's/^/      grpc-status=/' "$TRABAJO/rafaga"
aceptadas=$(awk '$1 == 0' "$TRABAJO/rafaga" | wc -l)
rechazadas=$(awk '$1 == 14' "$TRABAJO/rafaga" | wc -l)
rapidas=$(awk '$1 == 14 && $2 < 1.0' "$TRABAJO/rafaga" | wc -l)
desbordes=$(curl -s "http://127.0.0.1:$PUERTO_METRICAS/stats/prometheus" \
    | awk '/^envoy_cluster_upstream_rq_pending_overflow\{envoy_cluster_name="monolito"\}/ {print $2}')
echo "      aceptadas=$aceptadas rechazadas_UNAVAILABLE=$rechazadas rechazadas_sin_esperar=$rapidas desbordes_en_metricas=${desbordes:-0}"
esperar "Hay llamadas rechazadas con UNAVAILABLE por saturación" "$([ "$rechazadas" -ge 1 ] && echo si || echo no)" "si"
esperar "Los rechazos no esperan al backend" "$([ "$rapidas" -eq "$rechazadas" ] && echo si || echo no)" "si"
esperar "No se aceptan más de las permitidas (2 en curso + 1 pendiente)" "$([ "$aceptadas" -le 3 ] && echo si || echo no)" "si"
esperar "Toda llamada termina aceptada o rechazada" "$((aceptadas + rechazadas))" "8"
esperar "El desborde aparece en las métricas" "$([ "${desbordes:-0}" -ge 1 ] && echo si || echo no)" "si"

echo
echo "== 6. gRPC-Web: el navegador llega a los mismos métodos, con las mismas reglas"
renderizar --set rutas.reservarAsiento.destino=inventario --set rutas.crearOrden.destino=rechazar
arrancar_fachada
WEB=application/grpc-web+proto
esperar "ListarEventos por gRPC-Web va al monolito" "$(llamar_web /ticketera.v1.CatalogoService/ListarEventos)" "200 monolito 0 $WEB"
esperar "ReservarAsiento por gRPC-Web va a inventario" "$(llamar_web /ticketera.v1.InventarioService/ReservarAsiento)" "200 inventario 0 $WEB"
esperar "ValidarBoleto por gRPC-Web va al monolito" "$(llamar_web /ticketera.v1.BoletosService/ValidarBoleto)" "200 monolito 0 $WEB"
esperar "Un método en pausa responde UNAVAILABLE al navegador" "$(llamar_web /ticketera.v1.OrdenesService/CrearOrden)" "200 - 14 $WEB"
esperar "PagosService tampoco se publica por gRPC-Web" "$(llamar_web /ticketera.v1.PagosService/CobrarOrden)" "404 - - $WEB"
esperar "La misma ruta sigue aceptando gRPC normal" "$(llamar /ticketera.v1.InventarioService/ReservarAsiento)" "200 inventario 0"

echo
if [ "$FALLAS" -eq 0 ]; then
    echo "RESULTADO: PASA"
    echo "Evidencia: ${EVIDENCIA#"${FASE%/*}"/}"
    exit 0
fi
echo "RESULTADO: FALLA ($FALLAS comprobaciones)"
exit 1
