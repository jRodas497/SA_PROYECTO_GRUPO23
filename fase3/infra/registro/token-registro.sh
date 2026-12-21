#!/bin/sh
# Token de acceso de corta duración para publicar en Artifact Registry desde el agente de Jenkins (T12).
# Sin llaves: el token proyectado de la cuenta de Kubernetes del agente se cambia en STS por un token federado,
# y con ese IAM Credentials entrega un token de la cuenta t23-jenkins que dura 30 minutos.
#
# Uso (en un contenedor del agente con sh y curl):
#   AUDIENCIA=<terraform output audiencia_jenkins> CUENTA_SERVICIO=<terraform output cuenta_jenkins> \
#     fase3/infra/registro/token-registro.sh |
#     docker login us-central1-docker.pkg.dev -u oauth2accesstoken --password-stdin
#
# La salida es solo el token. Opcionales: TOKEN_K8S (por defecto /var/run/secrets/gcp/token), DURACION (1800s).
set -eu

: "${AUDIENCIA:?falta AUDIENCIA (terraform output audiencia_jenkins)}"
: "${CUENTA_SERVICIO:?falta CUENTA_SERVICIO (terraform output cuenta_jenkins)}"
TOKEN_K8S=${TOKEN_K8S:-/var/run/secrets/gcp/token}
DURACION=${DURACION:-1800s}
URL_STS=${URL_STS:-https://sts.googleapis.com/v1/token}
URL_IAM=${URL_IAM:-https://iamcredentials.googleapis.com/v1}

if [ ! -r "$TOKEN_K8S" ]; then
    echo "No se puede leer el token proyectado en $TOKEN_K8S (volumen serviceAccountToken del pod)" >&2
    exit 1
fi

# Valor de un campo de texto de una respuesta JSON, aunque venga en varias líneas
campo() {
    tr -d '\n' | sed -n "s/.*\"$1\"[[:space:]]*:[[:space:]]*\"\([^\"]*\)\".*/\1/p"
}

# 1. STS valida el token de Kubernetes con las claves del clúster y devuelve un token federado.
#    El token viaja por la entrada estándar de curl: no queda en los argumentos de ningún proceso.
federado=$(
    printf '{"audience":"%s","grantType":"%s","requestedTokenType":"%s","scope":"%s","subjectTokenType":"%s","subjectToken":"%s"}' \
        "$AUDIENCIA" \
        "urn:ietf:params:oauth:grant-type:token-exchange" \
        "urn:ietf:params:oauth:token-type:access_token" \
        "https://www.googleapis.com/auth/cloud-platform" \
        "urn:ietf:params:oauth:token-type:jwt" \
        "$(cat "$TOKEN_K8S")" |
        curl -fsS --max-time 20 -H 'Content-Type: application/json' --data @- "$URL_STS" | campo access_token
)
if [ -z "$federado" ]; then
    echo "STS no devolvió un token federado (revisar audiencia, JWKS subido y sujeto permitido)" >&2
    exit 1
fi

# 2. Con el token federado, IAM Credentials entrega un token de la cuenta de Jenkins (roles/iam.workloadIdentityUser)
acceso=$(
    printf 'Authorization: Bearer %s\n' "$federado" |
        curl -fsS --max-time 20 -H @- -H 'Content-Type: application/json' \
            --data "{\"scope\":[\"https://www.googleapis.com/auth/cloud-platform\"],\"lifetime\":\"$DURACION\"}" \
            "$URL_IAM/projects/-/serviceAccounts/$CUENTA_SERVICIO:generateAccessToken" | campo accessToken
)
if [ -z "$acceso" ]; then
    echo "IAM Credentials no devolvió un token de acceso (revisar el permiso sobre $CUENTA_SERVICIO)" >&2
    exit 1
fi

printf '%s\n' "$acceso"
