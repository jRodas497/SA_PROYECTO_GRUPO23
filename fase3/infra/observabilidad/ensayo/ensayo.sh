#!/usr/bin/env bash
# ensayo.sh provoca de a una las fallas del ensayo de alertas, mide cuánto tarda cada alerta y deja todo como estaba
# Uso:
#   ensayo.sh lista                          escenarios, alerta que se espera y cómo se restaura
#   ensayo.sh alertas                        alertas de Prometheus con su estado
#   ensayo.sh provocar  <escenario>          aplica la falla y anota la hora UTC
#   ensayo.sh esperar   <alerta> [minutos]   espera la alerta en firing (15 minutos por defecto) y dice cuánto tardó
#   ensayo.sh restaurar <escenario>          deshace la falla
#   ensayo.sh correo                         manda una alerta de prueba a Alertmanager y la resuelve al minuto
# Las alertas de los SLO necesitan compras en curso (más de 3 llamadas de la compra por minuto); sin tráfico no se disparan.
# Variables: FALLAS (25), LATENCIA (400ms), BLOQUEO_S (480), DESPLAZAMIENTO (150).
# Necesita kubectl con permisos de administrador y python3.
set -euo pipefail

# APLICACION es el namespace de los servicios
APLICACION=aplicacion
# OBSERVABILIDAD es el namespace del stack
OBSERVABILIDAD=observabilidad
# PROMETHEUS es el pod de Prometheus del release monitoreo
PROMETHEUS=prometheus-monitoreo-kube-prometheus-prometheus-0
# ALERTMANAGER es el pod de Alertmanager del release monitoreo
ALERTMANAGER=alertmanager-monitoreo-kube-prometheus-alertmanager-0
# REPLICAS es la anotación donde se guarda cuántas réplicas tenía un Deployment antes de llevarlo a cero
REPLICAS=ensayo.ticketera/replicas
# EMISOR es la anotación donde se guarda el emisor original del certificado
EMISOR=ensayo.ticketera/emisor
# GRUPO es el grupo de consumidores de la Saga, el único del clúster
GRUPO=ordenes-saga
# TOPICO es el tópico de la Saga que se rebobina para crear lag
TOPICO=pago-aprobado
# FALLAS es el porcentaje de cobros que falla en pagos-errores
FALLAS=${FALLAS:-25}
# LATENCIA es la espera que se suma a cada cobro en pagos-latencia
LATENCIA=${LATENCIA:-400ms}
# BLOQUEO_S es cuántos segundos dura el bloqueo de reserva-lenta
BLOQUEO_S=${BLOQUEO_S:-480}
# DESPLAZAMIENTO es cuántos mensajes por partición se rebobina en kafka-lag
DESPLAZAMIENTO=${DESPLAZAMIENTO:-150}

# uso muestra la ayuda de la cabecera y termina con error
uso() {
    sed -n '3,12p' "$0" | sed 's/^# \{0,1\}//' >&2
    exit 2
}

# hora devuelve la hora UTC actual
hora() { date -u +%Y-%m-%dT%H:%M:%SZ; }

# anotar escribe una línea con la hora UTC
anotar() { printf '%s  %s\n' "$(hora)" "$*"; }

# lista muestra los escenarios, la alerta que se espera y cómo se restaura
lista() {
    cat <<'FIN'
escenario         alerta que se espera                         qué hace y cómo se restaura
pagos-errores     CompraConsumoRapido y CompraConsumoLento     PAGOS_FALLAS_PORCENTAJE en Pagos; se quita la variable
pagos-latencia    AnomaliaDetectada (objetivo=pagos)           PAGOS_LATENCIA en Pagos; se quita la variable
reserva-lenta     ReservaConsumoRapido y ReservaConsumoLento   bloquea inventario.asientos_evento BLOQUEO_S s; se corta la sesión
pagos-caido       ServicioCaido (servicio=pagos)               Pagos a cero réplicas; vuelve a las que tenía
detector-apagado  DetectorSinDatos                             detector a cero réplicas; vuelve a las que tenía
kafka-lag         KafkaLagAlto                                 monolito a cero y rebobina ordenes-saga; vuelve el monolito
certificado       CertificadoNoListo                           emisor que no existe en ticketera-tls; vuelve el emisor
FIN
    echo
    echo "NodoNoListo se ensaya apagando una VM a mano: docs/plataforma-ensayo.md, sección 3.4."
}

# consultar_alertas devuelve el JSON de /api/v1/alerts leído dentro del pod de Prometheus
consultar_alertas() {
    kubectl -n "$OBSERVABILIDAD" exec "$PROMETHEUS" -c prometheus -- wget -qO- http://localhost:9090/api/v1/alerts
}

# alertas muestra cada alerta de Prometheus con su estado, servicio y desde cuándo está activa
alertas() {
    consultar_alertas | python3 -I -c '
import json, sys
filas = json.load(sys.stdin)["data"]["alerts"]
if not filas:
    print("Sin alertas")
for a in sorted(filas, key=lambda a: (a["labels"]["alertname"], a["state"])):
    e = a["labels"]
    donde = e.get("servicio") or e.get("objetivo") or e.get("node") or e.get("name") or e.get("topic") or ""
    print("{:<22} {:<8} {:<20} {}".format(e["alertname"], a["state"], donde, a.get("activeAt", "")[:19]))
'
}

# en_firing termina bien si la alerta indicada está en firing
en_firing() {
    consultar_alertas | python3 -I -c '
import json, sys
nombre = sys.argv[1]
filas = json.load(sys.stdin)["data"]["alerts"]
sys.exit(0 if any(a["labels"]["alertname"] == nombre and a["state"] == "firing" for a in filas) else 1)
' "$1"
}

# esperar consulta cada 15 s hasta que la alerta está en firing o se pasa el plazo, y dice cuánto tardó
esperar() {
    local alerta=${1:-} minutos=${2:-15} inicio
    [ -n "$alerta" ] || uso
    [[ $minutos =~ ^[0-9]+$ ]] || { echo "minutos inválido: $minutos" >&2; exit 2; }
    inicio=$(date +%s)
    anotar "esperando $alerta, hasta $minutos min"
    until en_firing "$alerta"; do
        if [ $(( $(date +%s) - inicio )) -ge $(( minutos * 60 )) ]; then
            anotar "$alerta no llegó en $minutos min"
            exit 1
        fi
        sleep 15
    done
    anotar "$alerta en firing a los $(( $(date +%s) - inicio )) s"
}

# a_cero guarda las réplicas del Deployment en una anotación y lo lleva a cero
a_cero() {
    local despliegue=$1 actuales
    actuales=$(kubectl -n "$APLICACION" get deploy "$despliegue" -o jsonpath='{.spec.replicas}')
    if [ "$actuales" = 0 ]; then
        echo "$despliegue ya está en cero" >&2
        return 0
    fi
    kubectl -n "$APLICACION" annotate deploy "$despliegue" --overwrite "$REPLICAS=$actuales" >/dev/null
    kubectl -n "$APLICACION" scale deploy "$despliegue" --replicas=0
    anotar "$despliegue de $actuales réplicas a cero"
}

# devolver_replicas vuelve el Deployment a las réplicas guardadas, quita la anotación y espera a que esté listo
devolver_replicas() {
    local despliegue=$1 guardadas
    guardadas=$(kubectl -n "$APLICACION" get deploy "$despliegue" -o go-template="{{index .metadata.annotations \"$REPLICAS\"}}" 2>/dev/null || true)
    if ! [[ $guardadas =~ ^[1-9][0-9]*$ ]]; then
        echo "$despliegue no tiene réplicas guardadas por el ensayo; no se cambia" >&2
        return 0
    fi
    kubectl -n "$APLICACION" scale deploy "$despliegue" --replicas="$guardadas"
    kubectl -n "$APLICACION" annotate deploy "$despliegue" "$REPLICAS-" >/dev/null
    kubectl -n "$APLICACION" rollout status deploy "$despliegue" --timeout=5m
    anotar "$despliegue de vuelta en $guardadas réplicas"
}

# primario devuelve el pod primario de PostgreSQL
primario() {
    kubectl -n datos get pods -l cnpg.io/cluster=postgres,cnpg.io/instanceRole=primary -o jsonpath='{.items[0].metadata.name}'
}

# broker devuelve un pod broker de Kafka
broker() {
    kubectl -n plataforma get pods -l strimzi.io/cluster=ticketera,strimzi.io/broker-role=true -o jsonpath='{.items[0].metadata.name}'
}

# grupos corre kafka-consumer-groups.sh en un broker con los argumentos dados
grupos() {
    kubectl -n plataforma exec "$(broker)" -- /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 "$@"
}

# bloquear toma el bloqueo exclusivo de asientos_evento durante BLOQUEO_S segundos; las lecturas siguen, las reservas esperan
bloquear() {
    [[ $BLOQUEO_S =~ ^[0-9]+$ ]] || { echo "BLOQUEO_S inválido: $BLOQUEO_S" >&2; exit 2; }
    anotar "bloqueo de inventario.asientos_evento por $BLOQUEO_S s; desde otra terminal, 'restaurar reserva-lenta' lo corta antes"
    kubectl -n datos exec "$(primario)" -c postgres -- psql -X -v ON_ERROR_STOP=1 \
        "dbname=inventario application_name=ensayo-bloqueo" \
        -c "BEGIN; LOCK TABLE inventario.asientos_evento IN EXCLUSIVE MODE; SELECT pg_sleep($BLOQUEO_S); COMMIT;"
    anotar "bloqueo terminado"
}

# desbloquear corta la sesión del bloqueo si sigue abierta
desbloquear() {
    kubectl -n datos exec "$(primario)" -c postgres -- psql -X -d inventario -At \
        -c "SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity WHERE application_name = 'ensayo-bloqueo'"
    anotar "sesiones del bloqueo cortadas"
}

# rebobinar lleva el monolito a cero y retrocede el grupo de la Saga DESPLAZAMIENTO mensajes por partición
rebobinar() {
    [[ $DESPLAZAMIENTO =~ ^[0-9]+$ ]] || { echo "DESPLAZAMIENTO inválido: $DESPLAZAMIENTO" >&2; exit 2; }
    a_cero monolito
    kubectl -n "$APLICACION" wait --for=delete pod -l app.kubernetes.io/name=monolito --timeout=3m
    grupos --group "$GRUPO" --topic "$TOPICO" --reset-offsets --shift-by "-$DESPLAZAMIENTO" --execute
    grupos --describe --group "$GRUPO"
    anotar "grupo $GRUPO rebobinado $DESPLAZAMIENTO mensajes por partición en $TOPICO"
}

# romper_emisor guarda el emisor de ticketera-tls y lo cambia por uno que no existe; el Secret y el sitio no cambian
romper_emisor() {
    local actual
    actual=$(kubectl -n borde get certificate ticketera-tls -o jsonpath='{.spec.issuerRef.name}')
    if [ "$actual" = ensayo-no-existe ]; then
        echo "ticketera-tls ya apunta al emisor del ensayo" >&2
        return 0
    fi
    kubectl -n borde annotate certificate ticketera-tls --overwrite "$EMISOR=$actual" >/dev/null
    kubectl -n borde patch certificate ticketera-tls --type merge -p '{"spec":{"issuerRef":{"name":"ensayo-no-existe"}}}'
    anotar "ticketera-tls de $actual a ensayo-no-existe"
}

# devolver_emisor vuelve el emisor guardado en la anotación y espera a que el certificado esté listo
devolver_emisor() {
    local guardado
    guardado=$(kubectl -n borde get certificate ticketera-tls -o go-template="{{index .metadata.annotations \"$EMISOR\"}}" 2>/dev/null || true)
    if ! [[ $guardado =~ ^[a-z0-9][a-z0-9.-]*$ ]]; then
        echo "ticketera-tls no tiene emisor guardado; se devuelve con: cd fase3/infra/ansible && ansible-playbook borde.yml" >&2
        return 1
    fi
    kubectl -n borde patch certificate ticketera-tls --type merge -p "{\"spec\":{\"issuerRef\":{\"name\":\"$guardado\"}}}"
    kubectl -n borde annotate certificate ticketera-tls "$EMISOR-" >/dev/null
    kubectl -n borde wait --for=condition=Ready certificate ticketera-tls --timeout=5m
    anotar "ticketera-tls de vuelta con $guardado"
}

# provocar aplica la falla del escenario
provocar() {
    case ${1:-} in
        pagos-errores)
            kubectl -n "$APLICACION" set env deploy/pagos "PAGOS_FALLAS_PORCENTAJE=$FALLAS"
            kubectl -n "$APLICACION" rollout status deploy/pagos --timeout=5m
            anotar "Pagos falla el $FALLAS % de los cobros" ;;
        pagos-latencia)
            kubectl -n "$APLICACION" set env deploy/pagos "PAGOS_LATENCIA=$LATENCIA"
            kubectl -n "$APLICACION" rollout status deploy/pagos --timeout=5m
            anotar "Pagos espera $LATENCIA en cada cobro" ;;
        reserva-lenta) bloquear ;;
        pagos-caido) a_cero pagos ;;
        detector-apagado) a_cero detector ;;
        kafka-lag) rebobinar ;;
        certificado) romper_emisor ;;
        *) uso ;;
    esac
}

# restaurar deshace la falla del escenario
restaurar() {
    case ${1:-} in
        pagos-errores)
            kubectl -n "$APLICACION" set env deploy/pagos PAGOS_FALLAS_PORCENTAJE-
            kubectl -n "$APLICACION" rollout status deploy/pagos --timeout=5m
            anotar "Pagos sin fallas inyectadas" ;;
        pagos-latencia)
            kubectl -n "$APLICACION" set env deploy/pagos PAGOS_LATENCIA-
            kubectl -n "$APLICACION" rollout status deploy/pagos --timeout=5m
            anotar "Pagos sin latencia inyectada" ;;
        reserva-lenta) desbloquear ;;
        pagos-caido) devolver_replicas pagos ;;
        detector-apagado) devolver_replicas detector ;;
        kafka-lag)
            devolver_replicas monolito
            grupos --describe --group "$GRUPO" ;;
        certificado) devolver_emisor ;;
        *) uso ;;
    esac
}

# correo manda una alerta de prueba con amtool desde el pod de Alertmanager y la resuelve un minuto después
correo() {
    local am=(kubectl -n "$OBSERVABILIDAD" exec "$ALERTMANAGER" -c alertmanager -- amtool --alertmanager.url=http://localhost:9093)
    "${am[@]}" alert add PruebaDeCorreo equipo=ticketera severity=advertencia servicio=prueba \
        --annotation=resumen="Prueba del envío de correo" \
        --annotation=significado="No es una falla: comprueba que las alertas llegan" \
        --annotation=runbook="fase3/docs/operacion-runbook.md#probar-el-envío"
    anotar "PruebaDeCorreo enviada; el correo con [ALERTA] llega a los ~30 s"
    sleep 60
    "${am[@]}" alert add PruebaDeCorreo equipo=ticketera severity=advertencia servicio=prueba --end="$(hora)"
    anotar "PruebaDeCorreo resuelta; el correo con [RESUELTA] llega a los ~5 min"
}

case ${1:-} in
    lista) lista ;;
    alertas) alertas ;;
    esperar) esperar "${2:-}" "${3:-15}" ;;
    provocar) provocar "${2:-}" ;;
    restaurar) restaurar "${2:-}" ;;
    correo) correo ;;
    *) uso ;;
esac
