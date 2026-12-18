#!/bin/sh
# Prueba de humo por la fachada después de desplegar (T15). No necesita credenciales. Corre en el contenedor grpcurl.
# Uso: [DIRECCION=<host:puerto>] infra/jenkins/humo.sh   Termina con 1 en la primera comprobación que falla.
set -eu
DIRECCION=${DIRECCION:-fachada.plataforma.svc.cluster.local:8080}
cd "$(dirname "$0")/../../proto"

# comprobar NOMBRE TEXTO_ESPERADO PROTO METODO
comprobar() {
    salida=$(grpcurl -plaintext -max-time 10 -import-path . -proto "$3" "$DIRECCION" "$4" 2>&1) || true
    case "$salida" in
    *"$2"*) echo "PASA  $1" ;;
    *) echo "FALLA $1: $salida"; exit 1 ;;
    esac
}

comprobar "El monolito está sano" '"status": "SERVING"' health.proto grpc.health.v1.Health/Check
# Sin token, la respuesta correcta es UNAUTHENTICATED: demuestra que la ruta llega al servicio y que valida el JWT
comprobar "Catálogo exige token" 'Code: Unauthenticated' catalogo.proto ticketera.v1.CatalogoService/ListarEventos
comprobar "Inventario exige token" 'Code: Unauthenticated' inventario.proto ticketera.v1.InventarioService/ObtenerDisponibilidad
comprobar "Órdenes exige token" 'Code: Unauthenticated' ordenes.proto ticketera.v1.OrdenesService/ConsultarOrden
