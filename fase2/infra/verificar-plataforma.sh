#!/usr/bin/env bash
# Verifica la plataforma desplegada (T19-T23) y guarda la evidencia: datos, Kafka, Schema Registry, Keycloak,
# fachada, HPA y Prometheus. No modifica nada salvo un pod temporal de pruebas que se borra al final.
# Uso: infra/verificar-plataforma.sh      Códigos de salida: 0 pasa, 1 falla.
set -uo pipefail

FASE=$(cd "$(dirname "$0")/.." && pwd)
CORRIDA="plataforma-$(date -u +%Y%m%dT%H%M%SZ)"
EVIDENCIA=${EVIDENCIA:-$FASE/docs/evidencias/plataforma/$CORRIDA.txt}
FALLAS=0
mkdir -p "$(dirname "$EVIDENCIA")"
exec > >(tee "$EVIDENCIA") 2>&1

esperar() {
    if [ "$2" = "$3" ]; then echo "PASA  $1: $2"; else echo "FALLA $1: obtenido '$2', esperado '$3'"; FALLAS=$((FALLAS + 1)); fi
}
listo() { kubectl -n "$1" get "$2" -o jsonpath='{.status.readyReplicas}' 2>/dev/null; }

echo "Verificación de la plataforma $CORRIDA ($(date -u +%FT%TZ))"
kubectl get nodes -L ticketera.io/datos

echo
echo "== Datos"
kubectl -n datos get statefulset,pvc,pods -o wide
esperar "PostgreSQL listo" "$(listo datos statefulset/postgres)" "1"
esperar "Redis listo" "$(listo datos statefulset/redis)" "1"
esperar "PVC de PostgreSQL Bound" "$(kubectl -n datos get pvc datos-postgres-0 -o jsonpath='{.status.phase}')" "Bound"
# Cada rol entra a su base y no a la de otro; la contraseña viaja por stdin, no aparece en argumentos ni en la salida
for par in monolito:ticketera inventario:inventario pagos:pagos keycloak:keycloak; do
    rol=${par%%:*}; propia=${par#*:}
    for base in ticketera inventario pagos keycloak; do
        if [ "$base" = "$propia" ]; then esperado=ok; else esperado=error; fi
        # Por la red del Service (scram-sha-256), no por 127.0.0.1: así también se prueba la contraseña
        obtenido=$(kubectl -n datos exec -i postgres-0 -- sh -c \
            "PGPASSWORD=\"\$(cat)\" psql -X -h postgres.datos.svc.cluster.local -U $rol -d $base -c 'SELECT 1' >/dev/null 2>&1 && echo ok || echo error" \
            < <(kubectl -n datos get secret postgres-roles -o "jsonpath={.data.$rol}" | base64 -d))
        esperar "rol $rol -> base $base" "$obtenido" "$esperado"
    done
done
kubectl -n datos exec postgres-0 -- sh -s inventario estado < "$FASE/infra/datos/postgres/corte/corte.sh" 2>/dev/null
kubectl -n datos exec postgres-0 -- sh -s pagos estado < "$FASE/infra/datos/postgres/corte/corte.sh" 2>/dev/null
esperar "Redis responde con contraseña" "$(kubectl -n datos exec redis-0 -- sh -c 'redis-cli ping' 2>/dev/null)" "PONG"
esperar "Redis rechaza sin contraseña" \
    "$(kubectl -n datos exec redis-0 -- sh -c 'REDISCLI_AUTH= redis-cli set x y' 2>/dev/null | grep -c NOAUTH)" "1"
esperar "Redis con AOF" "$(kubectl -n datos exec redis-0 -- sh -c 'redis-cli config get appendonly' 2>/dev/null | tail -1)" "yes"

echo
echo "== Kafka"
kubectl -n plataforma get kafka,kafkanodepool,kafkatopic
kubectl -n plataforma get pods -l strimzi.io/cluster=ticketera -o wide
esperar "Kafka Ready" "$(kubectl -n plataforma get kafka ticketera -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}')" "True"
esperar "Tres brokers en nodos distintos" \
    "$(kubectl -n plataforma get pods -l strimzi.io/pool-name=doble -o jsonpath='{range .items[*]}{.spec.nodeName}{"\n"}{end}' | sort -u | wc -l)" "3"
for t in $(grep -v '^#' "$FASE/infra/kafka/topicos.txt" | sed 's/#.*//' | tr -d ' ' | sed '/^$/d'); do
    esperar "KafkaTopic $t Ready" "$(kubectl -n plataforma get kafkatopic "$t" -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null)" "True"
done
broker=$(kubectl -n plataforma get pods -l strimzi.io/pool-name=doble -o jsonpath='{.items[0].metadata.name}')
kubectl -n plataforma exec "$broker" -c kafka -- bin/kafka-topics.sh --bootstrap-server localhost:9092 --describe \
    --topic reserva-creada 2>/dev/null
esperar "Sin particiones subreplicadas" "$(kubectl -n plataforma exec "$broker" -c kafka -- bin/kafka-topics.sh \
    --bootstrap-server localhost:9092 --describe --under-replicated-partitions 2>/dev/null | grep -c Partition)" "0"

echo
echo "== Schema Registry y Keycloak"
esperar "Schema Registry listo (2 réplicas)" "$(listo plataforma deployment/schema-registry)" "2"
# La imagen de Confluent trae python3 (lo usa el healthcheck de Compose de la Fase 1)
http_get() { kubectl -n plataforma exec deploy/schema-registry -- python3 -c \
    "import urllib.request,sys; print(urllib.request.urlopen(sys.argv[1], timeout=5).read().decode())" "$1" 2>/dev/null; }
sujetos=$(http_get http://localhost:8081/subjects)
echo "   sujetos: $sujetos"
esperar "Seis esquemas de la Fase 1 registrados" \
    "$(printf '%s' "$sujetos" | tr ',' '\n' | grep -c -- '-value')" "$(ls "$FASE"/avro/*.avsc | wc -l)"
esperar "Keycloak listo (2 réplicas)" "$(listo plataforma deployment/keycloak)" "2"
jwks=$(http_get http://keycloak.plataforma.svc.cluster.local:8080/realms/ticketera/protocol/openid-connect/certs)
esperar "JWKS del realm ticketera por la red interna" "$(printf '%s' "$jwks" | grep -c '"keys"')" "1"
emisor_cm=$(kubectl -n aplicacion get configmap plataforma-direcciones -o jsonpath='{.data.TICKETERA_SEGURIDAD_EMISOR}')
emisor_kc=$(kubectl -n plataforma get configmap keycloak-publico -o jsonpath='{.data.KC_HOSTNAME}')/realms/ticketera
esperar "El emisor que validan los servicios es el de Keycloak" "$emisor_cm" "$emisor_kc"

echo
echo "== Aplicación y fachada"
kubectl -n aplicacion get deploy,hpa,pdb -o wide 2>/dev/null
kubectl -n plataforma get deploy/fachada hpa/fachada pdb/fachada 2>/dev/null
esperar "Fachada lista (al menos 2 réplicas)" "$([ "$(listo plataforma deployment/fachada)" -ge 2 ] 2>/dev/null && echo si || echo no)" "si"
for d in $(kubectl -n aplicacion get deploy -o name 2>/dev/null); do
    esperar "$d con al menos 2 réplicas listas" "$([ "$(listo aplicacion "$d")" -ge 2 ] 2>/dev/null && echo si || echo no)" "si"
done
kubectl -n aplicacion get pods -o wide 2>/dev/null

echo
echo "== Observabilidad"
kubectl -n observabilidad get pods -o wide
esperar "Prometheus listo" "$(kubectl -n observabilidad get statefulset -l app.kubernetes.io/name=prometheus -o jsonpath='{.items[0].status.readyReplicas}')" "1"
# La imagen de Prometheus no trae wget ni curl: se consulta por el proxy de Services del API server.
# La consulta va codificada para URL (%3D%3D es ==).
prom() { kubectl get --raw \
    "/api/v1/namespaces/observabilidad/services/monitoreo-kube-prometheus-prometheus:9090/proxy/api/v1/query?query=$1" 2>/dev/null; }
esperar "Prometheus responde consultas" "$(prom 'vector(1)' | grep -c '"status":"success"')" "1"
caidos=$(prom 'count(up%3D%3D0)' | grep -o '"value":\[[^]]*\]' || true)
echo "   objetivos caídos según Prometheus: ${caidos:-ninguno}"
esperar "Lag de Kafka disponible en Prometheus" "$(prom 'count(kafka_consumergroup_lag)' | grep -c '"result":\[{')" "1"

echo
if [ "$FALLAS" -eq 0 ]; then echo "RESULTADO: PASA"; exit 0; fi
echo "RESULTADO: FALLA ($FALLAS comprobaciones)"
exit 1
