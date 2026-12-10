#!/usr/bin/env python3
"""Pide un token de un usuario de prueba del realm ticketera con código de autorización y PKCE, y muestra sus datos sin imprimirlo"""

import argparse
import base64
import hashlib
import html
import http.cookiejar
import json
import os
import re
import secrets
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

# CARPETA_FASE es la carpeta que contiene el archivo .env
CARPETA_FASE = Path(__file__).resolve().parents[1]

# VARIABLE_CONTRASENA nombra la variable con la contraseña de los usuarios de prueba
VARIABLE_CONTRASENA = "KEYCLOAK_CONTRASENA_USUARIOS_PRUEBA"

# CLIENTE es el cliente público del realm que usa código de autorización con PKCE
CLIENTE = "ticketera-web"

# REDIRECCION es la dirección registrada en el cliente; no hace falta que algo escuche en ella
REDIRECCION = "http://localhost:3000/"


# SinRedireccion entrega las respuestas de redirección en lugar de seguirlas
class SinRedireccion(urllib.request.HTTPRedirectHandler):
    # redirect_request anula el seguimiento de la redirección
    def redirect_request(self, *argumentos, **opciones):
        return None


# leer_configuracion devuelve las variables del archivo .env, reemplazadas por las del entorno cuando existen
def leer_configuracion():
    valores = {}
    archivo = CARPETA_FASE / ".env"
    if archivo.is_file():
        for linea in archivo.read_text(encoding="utf-8").splitlines():
            if "=" in linea and not linea.lstrip().startswith("#"):
                clave, valor = linea.split("=", 1)
                valores[clave.strip()] = valor.strip()
    valores.update(os.environ)
    return valores


# abrir ejecuta una petición y devuelve el código, la cabecera Location y el cuerpo, también en los errores HTTP
def abrir(abridor, peticion):
    try:
        with abridor.open(peticion, timeout=15) as respuesta:
            return respuesta.status, "", respuesta.read().decode()
    except urllib.error.HTTPError as error:
        return error.code, error.headers.get("Location", ""), error.read().decode(errors="replace")


# parametro devuelve un parámetro de la consulta de una dirección, o None si no está
def parametro(direccion, nombre):
    return urllib.parse.parse_qs(urllib.parse.urlparse(direccion).query).get(nombre, [None])[0]


# pedir_token recorre el flujo de código de autorización con PKCE S256 y devuelve el access token
def pedir_token(emisor, usuario, contrasena):
    base = f"{emisor}/protocol/openid-connect"
    galletas = http.cookiejar.CookieJar()
    abridor = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(galletas), SinRedireccion)
    verificador = secrets.token_urlsafe(48)
    reto = base64.urlsafe_b64encode(hashlib.sha256(verificador.encode()).digest()).rstrip(b"=").decode()
    estado = secrets.token_urlsafe(16)
    consulta = urllib.parse.urlencode({
        "client_id": CLIENTE,
        "response_type": "code",
        "scope": "openid",
        "redirect_uri": REDIRECCION,
        "state": estado,
        "code_challenge": reto,
        "code_challenge_method": "S256",
    })

    codigo_http, _, pagina = abrir(abridor, f"{base}/auth?{consulta}")
    formulario = re.search(r'action="([^"]+)"', pagina)
    if codigo_http != 200 or not formulario:
        sys.exit(f"Keycloak no mostró el formulario de acceso (HTTP {codigo_http}). ¿Está importado el realm?")

    for galleta in galletas:
        galleta.secure = False
    credenciales = urllib.parse.urlencode({"username": usuario, "password": contrasena}).encode()
    codigo_http, destino, _ = abrir(abridor, urllib.request.Request(html.unescape(formulario.group(1)), credenciales))
    codigo = parametro(destino, "code") if destino.startswith(REDIRECCION) else None
    if not codigo or parametro(destino, "state") != estado:
        sys.exit(f"No se pudo iniciar sesión como {usuario} (HTTP {codigo_http}). Revise el usuario y la contraseña.")

    canje = urllib.parse.urlencode({
        "grant_type": "authorization_code",
        "client_id": CLIENTE,
        "code": codigo,
        "redirect_uri": REDIRECCION,
        "code_verifier": verificador,
    }).encode()
    codigo_http, _, cuerpo = abrir(abridor, urllib.request.Request(f"{base}/token", canje))
    if codigo_http != 200:
        sys.exit(f"Keycloak rechazó el canje del código (HTTP {codigo_http}).")
    return json.loads(cuerpo)["access_token"]


# decodificar devuelve el contenido de una parte del token, sin verificar la firma
def decodificar(token, indice):
    parte = token.split(".")[indice]
    return json.loads(base64.urlsafe_b64decode(parte + "=" * (-len(parte) % 4)))


# mostrar imprime los datos del token que sirven para diagnosticar, nunca el token
def mostrar(usuario, token):
    cabecera = decodificar(token, 0)
    reclamos = decodificar(token, 1)
    audiencia = reclamos.get("aud", [])
    print(f"usuario: {usuario}")
    print(f"sub:     {reclamos.get('sub')}")
    print(f"iss:     {reclamos.get('iss')}")
    print(f"aud:     {', '.join(audiencia) if isinstance(audiencia, list) else audiencia}")
    print(f"exp:     quedan {max(0, int(reclamos['exp'] - time.time()))} s")
    print(f"kid:     {cabecera.get('kid', '')[:8]}")
    print(f"roles:   {', '.join(reclamos.get('realm_access', {}).get('roles', []))}")


# raiz_del_repositorio devuelve la carpeta que contiene .git, o la carpeta de la fase si no hay ninguna
def raiz_del_repositorio():
    return next((carpeta for carpeta in CARPETA_FASE.parents if (carpeta / ".git").exists()), CARPETA_FASE)


# destino_seguro resuelve la ruta donde guardar el token y la rechaza si queda dentro del repositorio
def destino_seguro(ruta):
    destino = Path(ruta).expanduser().resolve()
    if destino.is_relative_to(raiz_del_repositorio()):
        sys.exit("El token no se puede guardar dentro del repositorio.")
    return destino


# guardar escribe el token en un archivo que solo puede leer su dueño
def guardar(destino, token):
    try:
        descriptor = os.open(destino, os.O_WRONLY | os.O_CREAT | os.O_TRUNC | os.O_NOFOLLOW, 0o600)
        with os.fdopen(descriptor, "w", encoding="ascii") as archivo:
            os.fchmod(archivo.fileno(), 0o600)
            archivo.write(token)
    except OSError as error:
        sys.exit(f"No se pudo guardar el token en {destino}: {error.strerror}")


# main lee los argumentos, pide el token, muestra sus datos y lo guarda si se indica un archivo
def main():
    analizador = argparse.ArgumentParser(description=__doc__)
    analizador.add_argument("usuario", help="comprador1, organizador1 o admin1")
    analizador.add_argument("--guardar", metavar="ARCHIVO",
                            help="guarda el access token en un archivo con permisos 600 fuera del repositorio")
    argumentos = analizador.parse_args()
    destino = destino_seguro(argumentos.guardar) if argumentos.guardar else None

    configuracion = leer_configuracion()
    contrasena = configuracion.get(VARIABLE_CONTRASENA)
    if not contrasena:
        sys.exit(f"Falta la variable {VARIABLE_CONTRASENA}; defínala en {CARPETA_FASE / '.env'}.")
    puerto = configuracion.get("KEYCLOAK_PUERTO") or "18180"
    servidor = configuracion.get("KEYCLOAK_HOSTNAME") or f"http://localhost:{puerto}"

    try:
        token = pedir_token(f"{servidor}/realms/ticketera", argumentos.usuario, contrasena)
    except urllib.error.URLError as error:
        sys.exit(f"No se pudo conectar con Keycloak en {servidor}: {error.reason}")

    mostrar(argumentos.usuario, token)
    if destino:
        guardar(destino, token)
        print(f"token guardado en {destino}")


if __name__ == "__main__":
    main()
