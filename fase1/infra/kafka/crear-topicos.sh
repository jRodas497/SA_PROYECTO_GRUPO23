#!/bin/sh
# Crea cada tópico del archivo recibido como primer argumento, sin fallar si ya existe
set -eu

archivo="$1"

while IFS= read -r linea || [ -n "$linea" ]; do
    topico=$(printf '%s' "$linea" | sed 's/#.*//' | tr -d '[:space:]')
    if [ -z "$topico" ]; then
        continue
    fi
    /opt/kafka/bin/kafka-topics.sh \
        --bootstrap-server "$KAFKA_SERVIDOR" \
        --create --if-not-exists \
        --topic "$topico" \
        --partitions "$TOPICOS_PARTICIONES" \
        --replication-factor "$TOPICOS_REPLICAS"
done < "$archivo"

/opt/kafka/bin/kafka-topics.sh --bootstrap-server "$KAFKA_SERVIDOR" --list
