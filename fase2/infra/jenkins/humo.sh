#!/bin/sh
# Prueba de humo por la fachada después de desplegar (T15). No necesita credenciales. Corre en el contenedor grpcurl.
# Uso: [DIRECCION=<host:puerto>] [INTENTOS=12] [ESPERA=5] infra/jenkins/humo.sh
# Termina con 1 si una comprobación sigue fallando después de todos sus intentos.
#
# Por qué reintenta: helm --wait termina cuando los pods nuevos están listos, pero los viejos aún se apagan y Envoy
# refresca el DNS del Service headless cada 5 s (dns_refresh_rate). Durante esos segundos una llamada puede ir a la IP
# de un pod que ya no existe y fallar con "connection timeout". Con 12 intentos cada 5 s, el sistema tiene un minuto
# para converger; una falla real persiste y la prueba la sigue detectando.
set -eu
DIRECCION=${DIRECCION:-fachada.plataforma.svc.cluster.local:8080}
INTENTOS=${INTENTOS:-12}
ESPERA=${ESPERA:-5}
cd "$(dirname "$0")/../../proto"

# comprobar NOMBRE TEXTO_ESPERADO PROTO METODO
comprobar() {
    intento=1
    while :; do
        salida=$(grpcurl -plaintext -max-time 10 -import-path . -proto "$3" "$DIRECCION" "$4" 2>&1) || true
        case "$salida" in
        *"$2"*)
            echo "PASA  $1 (intento $intento)"
            return 0
            ;;
        esac
        if [ "$intento" -ge "$INTENTOS" ]; then
            echo "FALLA $1 después de $INTENTOS intentos: $salida"
            exit 1
        fi
        echo "      $1: intento $intento sin éxito, se repite en $ESPERA s"
        intento=$((intento + 1))
        sleep "$ESPERA"
    done
}

comprobar "El monolito está sano" '"status": "SERVING"' health.proto grpc.health.v1.Health/Check
# Sin token, la respuesta correcta es UNAUTHENTICATED: demuestra que la ruta llega al servicio y que valida el JWT
comprobar "Catálogo exige token" 'Code: Unauthenticated' catalogo.proto ticketera.v1.CatalogoService/ListarEventos
comprobar "Inventario exige token" 'Code: Unauthenticated' inventario.proto ticketera.v1.InventarioService/ObtenerDisponibilidad
comprobar "Órdenes exige token" 'Code: Unauthenticated' ordenes.proto ticketera.v1.OrdenesService/ConsultarOrden
