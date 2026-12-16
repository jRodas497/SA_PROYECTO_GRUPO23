#!/usr/bin/env bash
# Crea o actualiza las direcciones de la plataforma que leen los servicios (acuerdos-infra §8).
# El emisor de los tokens y el KC_HOSTNAME de Keycloak salen de la misma variable, para que nunca difieran.
# Uso: URL_PUBLICA_KEYCLOAK=http://<IP pública de un nodo>:30180 infra/k8s/direcciones.sh
set -euo pipefail

URL=${URL_PUBLICA_KEYCLOAK:?defina URL_PUBLICA_KEYCLOAK, por ejemplo http://34.10.20.30:30180}
URL=${URL%/}
[[ "$URL" =~ ^https?://[A-Za-z0-9.-]+(:[0-9]+)?$ ]] || { echo "URL_PUBLICA_KEYCLOAK no es una URL válida: $URL" >&2; exit 2; }

kubectl apply -f - <<EOF
apiVersion: v1
kind: ConfigMap
metadata:
  name: plataforma-direcciones
  namespace: aplicacion
  labels:
    app.kubernetes.io/part-of: ticketera
    ticketera.io/capa: aplicacion
data:
  POSTGRES_HOST: postgres.datos.svc.cluster.local
  POSTGRES_PUERTO: "5432"
  REDIS_HOST: redis.datos.svc.cluster.local
  REDIS_PUERTO: "6379"
  TICKETERA_EVENTOS_SERVIDORES: ticketera-kafka-bootstrap.plataforma.svc.cluster.local:9092
  TICKETERA_EVENTOS_REGISTRO_URL: http://schema-registry.plataforma.svc.cluster.local:8081
  TICKETERA_SEGURIDAD_EMISOR: $URL/realms/ticketera
  TICKETERA_SEGURIDAD_JWKS_URI: http://keycloak.plataforma.svc.cluster.local:8080/realms/ticketera/protocol/openid-connect/certs
---
apiVersion: v1
kind: ConfigMap
metadata:
  name: keycloak-publico
  namespace: plataforma
  labels:
    app.kubernetes.io/part-of: ticketera
    ticketera.io/capa: plataforma
data:
  KC_HOSTNAME: $URL
EOF
