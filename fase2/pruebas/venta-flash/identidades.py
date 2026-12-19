#!/usr/bin/env python3
"""Prepara los compradores de la venta flash: los crea en Keycloak si faltan y guarda un token vigente de cada uno.

Uso: pruebas/venta-flash/identidades.py --cantidad 50 --guardar ARCHIVO
El archivo queda fuera del repositorio y con permisos 600. Nunca se imprime un token ni una contraseña.

Los compradores (flash-001, flash-002...) usan la contraseña de los usuarios de prueba y entran por el mismo flujo que
un navegador (código de autorización con PKCE), así que el realm no necesita un cliente especial para la prueba.

Variables, del entorno o del .env de la fase: KEYCLOAK_ADMIN_USUARIO, KEYCLOAK_ADMIN_CONTRASENA,
KEYCLOAK_CONTRASENA_USUARIOS_PRUEBA y KEYCLOAK_HOSTNAME (dirección pública). KEYCLOAK_ADMIN_URL es la dirección para
administrar, por ejemplo un port-forward; si falta se usa la pública.
"""

import argparse
import json
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))
import token_usuario  # noqa: E402

# SIMULTANEOS limita los inicios de sesión a la vez: verificar una contraseña gasta CPU de Keycloak
SIMULTANEOS = 8


# exigir devuelve una variable obligatoria o termina con un mensaje
def exigir(configuracion, nombre):
    valor = configuracion.get(nombre)
    if not valor:
        sys.exit(f"Falta la variable {nombre}")
    return valor


# pedir hace una petición y devuelve la respuesta JSON
def pedir(direccion, cuerpo, cabeceras):
    with urllib.request.urlopen(urllib.request.Request(direccion, cuerpo, cabeceras), timeout=30) as respuesta:
        return json.loads(respuesta.read())


# crear_compradores registra los que faltan; los que ya existen no cambian
def crear_compradores(servidor, administrador, clave_administrador, nombres, contrasena):
    formulario = urllib.parse.urlencode({"grant_type": "password", "client_id": "admin-cli",
                                         "username": administrador, "password": clave_administrador}).encode()
    acceso = pedir(f"{servidor}/realms/master/protocol/openid-connect/token", formulario, {})["access_token"]
    usuarios = [{
        "username": nombre, "email": f"{nombre}@ticketera.example", "firstName": "Comprador", "lastName": nombre,
        "enabled": True, "emailVerified": True, "realmRoles": ["comprador"],
        "credentials": [{"type": "password", "value": contrasena, "temporary": False}],
    } for nombre in nombres]
    resultado = pedir(f"{servidor}/admin/realms/ticketera/partialImport",
                      json.dumps({"ifResourceExists": "SKIP", "users": usuarios}).encode(),
                      {"Authorization": f"Bearer {acceso}", "Content-Type": "application/json"})
    print(f"compradores: {resultado['added']} creados, {resultado['skipped']} ya existían")


# vigencia devuelve los segundos que le quedan a un token
def vigencia(token):
    return int(token_usuario.decodificar(token, 1)["exp"] - time.time())


def main():
    analizador = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    analizador.add_argument("--cantidad", type=int, default=50, help="compradores distintos (por defecto 50)")
    analizador.add_argument("--guardar", metavar="ARCHIVO", required=True, help="archivo fuera del repositorio")
    argumentos = analizador.parse_args()
    if not 1 <= argumentos.cantidad <= 999:
        analizador.error("--cantidad debe estar entre 1 y 999")
    destino = token_usuario.destino_seguro(argumentos.guardar)

    configuracion = token_usuario.leer_configuracion()
    contrasena = exigir(configuracion, token_usuario.VARIABLE_CONTRASENA)
    publico = configuracion.get("KEYCLOAK_HOSTNAME") or f"http://localhost:{configuracion.get('KEYCLOAK_PUERTO') or 18180}"
    nombres = [f"flash-{i:03d}" for i in range(1, argumentos.cantidad + 1)]

    try:
        crear_compradores(configuracion.get("KEYCLOAK_ADMIN_URL") or publico,
                          exigir(configuracion, "KEYCLOAK_ADMIN_USUARIO"), exigir(configuracion, "KEYCLOAK_ADMIN_CONTRASENA"),
                          nombres, contrasena)
        with ThreadPoolExecutor(SIMULTANEOS) as grupo:
            tokens = list(grupo.map(
                lambda nombre: token_usuario.pedir_token(f"{publico}/realms/ticketera", nombre, contrasena), nombres))
    except urllib.error.HTTPError as error:
        sys.exit(f"Keycloak respondió HTTP {error.code} en {urllib.parse.urlparse(error.url).path}")
    except urllib.error.URLError as error:
        sys.exit(f"No se pudo conectar con Keycloak: {error.reason}")

    token_usuario.guardar(destino, json.dumps([{"usuario": u, "token": t} for u, t in zip(nombres, tokens)]))
    print(f"tokens:      {len(tokens)}")
    print(f"vigencia:    {min(map(vigencia, tokens))} s")


if __name__ == "__main__":
    main()
