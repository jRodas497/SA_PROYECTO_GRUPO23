#!/usr/bin/env bash
# Instala Jenkins en plataforma y el namespace ci de sus agentes (T12, ADR-013). Es idempotente.
# Uso: infra/jenkins/instalar.sh [--rotar] [archivo.env]
#   Lee las variables JENKINS_* del mismo archivo que infra/secretos/crear-secretos.sh (por defecto secretos.env).
#   Sin --rotar, un Secret que ya existe no se toca. Los valores nunca se muestran ni pasan por argumentos.
# Requiere: kubectl con permisos de administrador, helm 4 y la plataforma instalada (namespaces y RBAC de jenkins).
set -euo pipefail

DIR=$(cd "$(dirname "$0")" && pwd)
CHART_VERSION=5.15.18
ROTAR=no
if [ "${1:-}" = "--rotar" ]; then ROTAR=si; shift; fi
ARCHIVO=${1:-$DIR/../secretos/secretos.env}

command -v kubectl >/dev/null || { echo "Falta kubectl" >&2; exit 2; }
command -v helm >/dev/null || { echo "Falta helm" >&2; exit 2; }
if [ -f "$ARCHIVO" ]; then
    set -a
    # shellcheck disable=SC1090
    . "$ARCHIVO"
    set +a
fi

b64() { printf '%s' "$1" | base64 -w0; }
existe() { kubectl -n plataforma get secret "$1" >/dev/null 2>&1; }

# secreto NOMBRE clave=VARIABLE...: crea el Secret con el valor de cada variable; sin --rotar conserva el existente
secreto() {
    local nombre=$1 par variable datos="" faltan=()
    shift
    if [ "$ROTAR" = no ] && existe "$nombre"; then
        echo "  plataforma/$nombre ya existe: se conserva"
        return
    fi
    for par in "$@"; do
        variable=${par#*=}
        [ -n "${!variable:-}" ] || faltan+=("$variable")
        datos+="  ${par%%=*}: $(b64 "${!variable:-}")"$'\n'
    done
    if [ ${#faltan[@]} -gt 0 ]; then
        echo "Faltan variables para plataforma/$nombre: ${faltan[*]} (ver infra/jenkins/README.md)" >&2
        exit 2
    fi
    printf 'apiVersion: v1\nkind: Secret\nmetadata:\n  name: %s\n  namespace: plataforma\ntype: Opaque\ndata:\n%s' \
        "$nombre" "$datos" | kubectl apply -f - >/dev/null
    echo "  plataforma/$nombre aplicado"
}

echo "Namespace ci, permisos, caché, cuota y red de los agentes"
kubectl apply -f "$DIR/ci.yaml"

echo "Secrets de Jenkins"
JENKINS_ADMIN_USUARIO=${JENKINS_ADMIN_USUARIO:-admin}
if [ -z "${JENKINS_ADMIN_CONTRASENA:-}" ] && ! existe jenkins-admin; then
    JENKINS_ADMIN_CONTRASENA=$(head -c 24 /dev/urandom | base64 | tr -d '/+=' | head -c 28)
fi
secreto jenkins-admin jenkins-admin-user=JENKINS_ADMIN_USUARIO jenkins-admin-password=JENKINS_ADMIN_CONTRASENA
secreto jenkins-credenciales github-usuario=JENKINS_GITHUB_USUARIO github-token=JENKINS_GITHUB_TOKEN \
    registro-usuario=JENKINS_REGISTRO_USUARIO registro-token=JENKINS_REGISTRO_TOKEN

echo "Chart de Jenkins $CHART_VERSION"
helm upgrade --install jenkins jenkins --repo https://charts.jenkins.io --version "$CHART_VERSION" \
    -n plataforma -f "$DIR/valores.yaml" --wait --timeout 10m
# JCasC no recarga los Secrets montados: con --rotar hay que reiniciar para que tome las credenciales nuevas
if [ "$ROTAR" = si ]; then
    kubectl -n plataforma rollout restart statefulset/jenkins
    kubectl -n plataforma rollout status statefulset/jenkins --timeout=10m
fi

cat <<'FIN'
Listo. Para entrar:
  kubectl -n plataforma port-forward svc/jenkins 8080:8080    # y abrir http://localhost:8080
  Usuario y contraseña: kubectl -n plataforma get secret jenkins-admin -o jsonpath='{.data.jenkins-admin-password}' | base64 -d
FIN
