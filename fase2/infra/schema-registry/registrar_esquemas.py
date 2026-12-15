#!/usr/bin/env python3
"""Registra en Schema Registry los esquemas de los eventos de dominio. Se puede repetir sin crear versiones nuevas"""

import json
import os
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

# TOPICOS relaciona cada evento con el tópico donde se publica; el sujeto es <tópico>-value
TOPICOS = {
    "ReservaCreada": "reserva-creada",
    "ReservaExpirada": "reserva-expirada",
    "OrdenCreada": "orden-creada",
    "PagoAprobado": "pago-aprobado",
    "PagoRechazado": "pago-rechazado",
    "BoletoEmitido": "boleto-emitido",
}

# COMPATIBILIDAD permite que un consumidor nuevo lea los mensajes escritos con la versión anterior
COMPATIBILIDAD = "BACKWARD"

# TIPO es el tipo de contenido de la API de Schema Registry
TIPO = "application/vnd.schemaregistry.v1+json"


# llamar envía una petición JSON a Schema Registry y devuelve la respuesta decodificada
def llamar(url, metodo="GET", cuerpo=None):
    datos = None if cuerpo is None else json.dumps(cuerpo).encode()
    peticion = urllib.request.Request(url, data=datos, method=metodo, headers={"Content-Type": TIPO})
    with urllib.request.urlopen(peticion, timeout=15) as respuesta:
        return json.loads(respuesta.read().decode())


# esperar reintenta hasta que Schema Registry responde
def esperar(registro, intentos=30):
    for _ in range(intentos):
        try:
            llamar(f"{registro}/subjects")
            return
        except (urllib.error.URLError, ConnectionError):
            time.sleep(2)
    sys.exit(f"Schema Registry no responde en {registro}")


# registrar fija la compatibilidad del sujeto, registra el esquema y devuelve su id y su versión
def registrar(registro, sujeto, esquema):
    llamar(f"{registro}/config/{sujeto}", "PUT", {"compatibility": COMPATIBILIDAD})
    cuerpo = {"schemaType": "AVRO", "schema": esquema}
    identificador = llamar(f"{registro}/subjects/{sujeto}/versions", "POST", cuerpo)["id"]
    version = llamar(f"{registro}/subjects/{sujeto}", "POST", cuerpo)["version"]
    return identificador, version


# main registra los seis esquemas de la carpeta indicada y termina con error si alguno falla
def main():
    registro = os.environ.get("SCHEMA_REGISTRY_URL", "http://127.0.0.1:18081").rstrip("/")
    carpeta = Path(sys.argv[1] if len(sys.argv) > 1 else Path(__file__).resolve().parents[2] / "avro")
    esperar(registro)
    fallas = 0
    for nombre, topico in TOPICOS.items():
        sujeto = f"{topico}-value"
        try:
            esquema = (carpeta / f"{nombre}.avsc").read_text(encoding="utf-8")
            identificador, version = registrar(registro, sujeto, esquema)
            print(f"registrado {sujeto:<24} id={identificador} version={version}")
        except urllib.error.HTTPError as error:
            fallas += 1
            print(f"ERROR {sujeto}: HTTP {error.code} {error.read().decode(errors='replace')}", file=sys.stderr)
        except OSError as error:
            fallas += 1
            print(f"ERROR {sujeto}: {error}", file=sys.stderr)
    sys.exit(1 if fallas else 0)


if __name__ == "__main__":
    main()
