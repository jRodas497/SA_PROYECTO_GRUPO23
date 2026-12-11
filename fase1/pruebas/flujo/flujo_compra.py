#!/usr/bin/env python3
"""Recorre con grpcurl el flujo completo de compra contra el monolito en ejecución.

Cada caso termina en PASA, FALLA o BLOQUEADO (el servicio todavía no existe). Nunca cuenta como aprobado lo que no
se pudo probar. Sale con 0 si todo pasa, 1 si algo falla y 2 si nada falla pero hay casos bloqueados u omitidos.
"""

import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path

FASE = Path(__file__).resolve().parents[2]
EVENTO = os.environ.get("EVENTO_ID", "28034012-fc1d-45dd-b034-1b324758f0dc")
DIRECCION = os.environ.get("GRPC_DIRECCION", "127.0.0.1:9090")
IMAGEN_GRPCURL = os.environ.get("IMAGEN_GRPCURL", "fullstorydev/grpcurl:v1.9.3")

CATALOGO = ("catalogo.proto", "ticketera.v1.CatalogoService/")
INVENTARIO = ("inventario.proto", "ticketera.v1.InventarioService/")
ORDENES = ("ordenes.proto", "ticketera.v1.OrdenesService/")

resultados = []


class Bloqueado(Exception):
    pass


class Respuesta:
    def __init__(self, proceso):
        self.ok = proceso.returncode == 0
        self.salida = proceso.stdout
        self.error = proceso.stderr
        self.datos = {}
        if self.ok and self.salida.lstrip().startswith("{"):
            self.datos = json.loads(self.salida)

    def tiene(self, codigo):
        """tiene indica si la llamada falló con ese código gRPC, por ejemplo Unauthenticated"""
        return not self.ok and f"Code: {codigo}" in self.error


def grpcurl(servicio, metodo, cuerpo=None, token=None, detallado=False):
    archivo, prefijo = servicio
    if shutil.which("grpcurl"):
        orden = ["grpcurl", "-import-path", str(FASE / "proto")]
    else:
        orden = ["docker", "run", "--rm", "--network", "host", "-e", "TOKEN",
                 "-v", f"{FASE / 'proto'}:/proto:ro", IMAGEN_GRPCURL, "-import-path", "/proto"]
    orden += ["-plaintext", "-proto", archivo, "-max-time", "20"]
    entorno = dict(os.environ)
    if token:
        # El token viaja por el entorno para que no aparezca en la lista de procesos
        entorno["TOKEN"] = token
        orden += ["-expand-headers", "-H", "authorization: Bearer ${TOKEN}"]
    if detallado:
        orden.append("-v")
    if cuerpo is not None:
        orden += ["-d", json.dumps(cuerpo)]
    orden += [DIRECCION, prefijo + metodo]
    respuesta = Respuesta(subprocess.run(orden, capture_output=True, text=True, env=entorno, timeout=60))
    if respuesta.tiene("Unimplemented"):
        raise Bloqueado(f"{prefijo}{metodo} responde Unimplemented")
    return respuesta


def token_de(usuario, carpeta):
    archivo = Path(carpeta) / usuario
    proceso = subprocess.run([str(FASE / "scripts" / "token_usuario.py"), usuario, "--guardar", str(archivo)],
                             capture_output=True, text=True)
    if proceso.returncode != 0:
        sys.exit(f"No se pudo pedir el token de {usuario}: {proceso.stderr.strip()}")
    return archivo.read_text()


def caso(nombre):
    """caso registra el resultado de una función de prueba"""
    def decorar(funcion):
        def ejecutar(*argumentos):
            try:
                detalle = funcion(*argumentos)
                anotar("PASA", nombre, detalle or "")
            except Bloqueado as motivo:
                anotar("BLOQUEADO", nombre, str(motivo))
            except AssertionError as motivo:
                anotar("FALLA", nombre, str(motivo))
        return ejecutar
    return decorar


def anotar(estado, nombre, detalle):
    resultados.append(estado)
    print(f"{estado:<10} {nombre}" + (f" — {detalle}" if detalle else ""), flush=True)


def exigir(condicion, mensaje):
    if not condicion:
        raise AssertionError(mensaje.strip()[:600])


def asientos(token):
    r = grpcurl(INVENTARIO, "ObtenerDisponibilidad", {"evento_id": EVENTO}, token)
    exigir(r.ok, r.error)
    return r.datos.get("asientos", [])


def asiento_libre(token):
    libres = [a for a in asientos(token) if a.get("estado") == "ESTADO_ASIENTO_DISPONIBLE"]
    exigir(libres, "no quedan asientos disponibles en el evento (¿se sembró el inventario?)")
    return libres[0]["asientoId"]


def estado_de(token, asiento_id):
    return next(a["estado"] for a in asientos(token) if a["asientoId"] == asiento_id)


def reservar(token, asiento_id, request_id):
    return grpcurl(INVENTARIO, "ReservarAsiento",
                   {"evento_id": EVENTO, "asiento_id": asiento_id, "request_id": request_id}, token)


def esperar_orden(token, orden_id, finales, segundos=60):
    limite = time.time() + segundos
    while True:
        r = grpcurl(ORDENES, "ConsultarOrden", {"orden_id": orden_id}, token)
        exigir(r.ok, r.error)
        orden = r.datos["orden"]
        if orden["estado"] in finales:
            return orden
        exigir(time.time() < limite, f"la orden sigue en {orden['estado']} después de {segundos} s")
        time.sleep(2)


@caso("Salud: liveness y readiness responden SERVING sin token")
def salud():
    for servicio in ("", "liveness", "readiness"):
        r = grpcurl(("health.proto", "grpc.health.v1.Health/"), "Check", {"service": servicio})
        exigir(r.ok and r.datos.get("status") == "SERVING", f"servicio '{servicio}': {r.salida}{r.error}")


@caso("Identidad: sin token responde Unauthenticated")
def sin_token():
    r = grpcurl(CATALOGO, "ListarEventos", {})
    exigir(r.tiene("Unauthenticated"), r.salida + r.error)


@caso("Identidad: un token alterado responde Unauthenticated")
def token_alterado(token):
    r = grpcurl(CATALOGO, "ListarEventos", {}, token[:-12] + "AAAAAAAAAAAA")
    exigir(r.tiene("Unauthenticated"), r.salida + r.error)


@caso("Catálogo: ListarEventos devuelve eventos")
def listar(token):
    r = grpcurl(CATALOGO, "ListarEventos", {}, token)
    exigir(r.ok and r.datos.get("eventos"), r.salida + r.error)
    return f"{len(r.datos['eventos'])} eventos"


@caso("Correlación: el x-correlation-id enviado vuelve en la respuesta")
def correlacion(token):
    identificador = f"flujo-{uuid.uuid4()}"
    archivo, prefijo = CATALOGO
    entorno = dict(os.environ, TOKEN=token)
    base = ["grpcurl", "-import-path", str(FASE / "proto")] if shutil.which("grpcurl") else \
        ["docker", "run", "--rm", "--network", "host", "-e", "TOKEN", "-v", f"{FASE / 'proto'}:/proto:ro",
         IMAGEN_GRPCURL, "-import-path", "/proto"]
    proceso = subprocess.run(base + ["-plaintext", "-proto", archivo, "-v", "-expand-headers",
                                     "-H", "authorization: Bearer ${TOKEN}", "-H", f"x-correlation-id: {identificador}",
                                     DIRECCION, prefijo + "ListarEventos"], capture_output=True, text=True, env=entorno)
    exigir(f"x-correlation-id: {identificador}" in proceso.stdout, proceso.stdout[:400] + proceso.stderr)
    return identificador


@caso("Roles: organizador-staff no puede reservar")
def rol_sin_permiso(token):
    r = reservar(token, "cualquiera", str(uuid.uuid4()))
    exigir(r.tiene("PermissionDenied"), r.salida + r.error)


@caso("Errores: reservar un asiento inexistente responde NotFound")
def asiento_inexistente(token):
    r = reservar(token, str(uuid.uuid4()), str(uuid.uuid4()))
    exigir(r.tiene("NotFound"), r.salida + r.error)


@caso("Reserva: se crea, el reintento no la duplica y otro pedido es rechazado")
def reserva_idempotente(token):
    asiento_id, request_id = asiento_libre(token), str(uuid.uuid4())
    primera = reservar(token, asiento_id, request_id)
    exigir(primera.ok, primera.error)
    repetida = reservar(token, asiento_id, request_id)
    exigir(repetida.ok and repetida.datos["reservaId"] == primera.datos["reservaId"],
           "el reintento no devolvió la misma reserva: " + repetida.salida + repetida.error)
    otra = reservar(token, asiento_id, str(uuid.uuid4()))
    exigir(otra.tiene("FailedPrecondition"), otra.salida + otra.error)
    return f"reservaId={primera.datos['reservaId']}"


def comprar(token):
    asiento_id = asiento_libre(token)
    reserva = reservar(token, asiento_id, str(uuid.uuid4()))
    exigir(reserva.ok, reserva.error)
    pedido = {"reserva_id": reserva.datos["reservaId"], "clave_idempotencia": str(uuid.uuid4())}
    creada = grpcurl(ORDENES, "CrearOrden", pedido, token)
    exigir(creada.ok, creada.error)
    return asiento_id, pedido, creada.datos["orden"]["ordenId"]


@caso("Compra exitosa: la orden se completa, hay boleto y repetir CrearOrden no la duplica")
def compra_exitosa(token):
    asiento_id, pedido, orden_id = comprar(token)
    repetida = grpcurl(ORDENES, "CrearOrden", pedido, token)
    exigir(repetida.ok and repetida.datos["orden"]["ordenId"] == orden_id,
           "CrearOrden repetido creó otra orden: " + repetida.salida + repetida.error)
    orden = esperar_orden(token, orden_id, {"ESTADO_ORDEN_COMPLETADA", "ESTADO_ORDEN_RECHAZADA"})
    exigir(orden["estado"] == "ESTADO_ORDEN_COMPLETADA", f"estado final {orden['estado']}")
    exigir(orden.get("boletoId") and orden.get("codigoQr"), "la orden completada no trae boleto")
    exigir(estado_de(token, asiento_id) == "ESTADO_ASIENTO_VENDIDO", "el asiento no quedó VENDIDO")
    return f"ordenId={orden_id} boletoId={orden['boletoId']}"


@caso("Pago rechazado: la orden queda RECHAZADA, sin boleto, y el asiento vuelve a estar libre")
def compra_rechazada(token):
    asiento_id, _, orden_id = comprar(token)
    orden = esperar_orden(token, orden_id, {"ESTADO_ORDEN_COMPLETADA", "ESTADO_ORDEN_RECHAZADA"})
    exigir(orden["estado"] == "ESTADO_ORDEN_RECHAZADA",
           f"estado final {orden['estado']} (¿está Pagos configurado para rechazar?)")
    exigir(not orden.get("boletoId"), "una orden rechazada no puede tener boleto")
    exigir(estado_de(token, asiento_id) == "ESTADO_ASIENTO_DISPONIBLE", "la compensación no liberó el asiento")
    return f"ordenId={orden_id}"


@caso("Expiración: pasados 10 minutos el asiento se libera y la reserva ya no sirve")
def expiracion(token_nuevo):
    token = token_nuevo()
    asiento_id = asiento_libre(token)
    reserva = reservar(token, asiento_id, str(uuid.uuid4()))
    exigir(reserva.ok, reserva.error)
    print("           esperando 10 min 30 s a que venza la reserva...", flush=True)
    time.sleep(630)
    token = token_nuevo()  # el token dura 5 minutos
    exigir(estado_de(token, asiento_id) == "ESTADO_ASIENTO_DISPONIBLE", "el asiento sigue ocupado")
    tarde = grpcurl(ORDENES, "CrearOrden",
                    {"reserva_id": reserva.datos["reservaId"], "clave_idempotencia": str(uuid.uuid4())}, token)
    exigir(tarde.tiene("FailedPrecondition"), tarde.salida + tarde.error)


@caso("Errores: consultar una orden inexistente responde NotFound")
def orden_inexistente(token):
    r = grpcurl(ORDENES, "ConsultarOrden", {"orden_id": str(uuid.uuid4())}, token)
    exigir(r.tiene("NotFound"), r.salida + r.error)


def main():
    analizador = argparse.ArgumentParser(description=__doc__)
    analizador.add_argument("--pagos-rechaza", action="store_true",
                            help="Pagos está configurado para rechazar: prueba la compensación en vez de la compra exitosa")
    analizador.add_argument("--con-expiracion", action="store_true", help="incluye el caso de 10 minutos")
    opciones = analizador.parse_args()

    with tempfile.TemporaryDirectory() as carpeta:
        comprador = token_de("comprador1", carpeta)
        organizador = token_de("organizador1", carpeta)
        salud()
        sin_token()
        token_alterado(comprador)
        listar(comprador)
        correlacion(comprador)
        rol_sin_permiso(organizador)
        asiento_inexistente(comprador)
        reserva_idempotente(comprador)
        if opciones.pagos_rechaza:
            compra_rechazada(comprador)
        else:
            compra_exitosa(comprador)
            anotar("OMITIDO", "Pago rechazado", "configure Pagos para rechazar y use --pagos-rechaza")
        orden_inexistente(comprador)
        if opciones.con_expiracion:
            expiracion(lambda: token_de("comprador1", carpeta))
        else:
            anotar("OMITIDO", "Expiración", "tarda 10 minutos; use --con-expiracion")

    resumen = {estado: resultados.count(estado) for estado in ("PASA", "FALLA", "BLOQUEADO", "OMITIDO")}
    print("\n" + "  ".join(f"{estado}={total}" for estado, total in resumen.items()))
    sys.exit(1 if resumen["FALLA"] else 2 if resumen["BLOQUEADO"] or resumen["OMITIDO"] else 0)


if __name__ == "__main__":
    main()
