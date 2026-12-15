#!/usr/bin/env python3
"""Reinicio del monolito a mitad de la Saga de compra.

Crea varias compras a la vez y mata el monolito con SIGKILL en cuanto la Saga empieza a avanzarlas. Con el monolito
abajo guarda qué órdenes quedaron en un paso intermedio; después lo vuelve a levantar y verifica que cada orden termina
una sola vez: un pago, una venta, un boleto y sus cuatro pasos sin repetir, todos con la correlación de su compra.

Uso: pruebas/saga/reinicio_a_mitad.py [COMPRAS]   (por omisión 30)
Requiere la pila de Compose arriba con TICKETERA_PAGOS_MODO=APROBAR y asientos sembrados (pruebas/sembrar_asientos.sh).
La evidencia queda en docs/evidencias/saga/reinicio-<fecha>.
Códigos de salida: 0 pasa, 1 falla, 2 no se puede ejecutar o la caída no alcanzó ninguna orden a la mitad.
"""

import concurrent.futures
import json
import subprocess
import sys
import tempfile
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path

# Reutiliza las utilidades de pruebas/flujo sin dejar __pycache__ en el repositorio
sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "flujo"))
import flujo_compra as flujo  # noqa: E402

FASE = flujo.FASE
INTERMEDIOS = "('PAGO_APROBADO', 'CONFIRMANDO_ASIENTO', 'PENDIENTE_BOLETO', 'COMPENSANDO')"
FINALES = "('COMPLETADA', 'RECHAZADA', 'EXPIRADA', 'COMPENSADA')"
# DISPARO es cuántas órdenes deben dejar PENDIENTE_PAGO antes del SIGKILL. La Outbox de Pagos publica cada segundo y
# su primera tanda puede traer un solo evento: con 2 la caída llega cuando el consumidor ya trabaja la tanda grande.
DISPARO = 2
# CAIDA son los segundos que el monolito queda abajo; ESPERA_FINAL, cuánto se espera a que todo termine al volver
CAIDA = 20
ESPERA_FINAL = 240
# CAMPOS son las llaves de cada registro JSON que pasan a la evidencia; ninguna lleva tokens ni códigos QR
CAMPOS = ("@timestamp", "level", "message", "operacion", "topico", "resultado", "ordenId", "eventId", "correlationId")


class NoConcluyente(Exception):
    """La caída no dejó ninguna orden en un paso intermedio: hay que repetir la prueba"""


def ahora():
    return datetime.now(timezone.utc)


def hora(instante):
    return instante.isoformat(timespec="milliseconds").replace("+00:00", "Z")


def docker(*argumentos):
    proceso = subprocess.run(["docker", *argumentos], capture_output=True, text=True, cwd=FASE, timeout=120)
    if proceso.returncode != 0:
        raise flujo.Bloqueado(f"docker {argumentos[0]} falló: {proceso.stderr.strip()[:300]}")
    return proceso.stdout.strip()


def tabla(consulta):
    """tabla devuelve el resultado de una consulta con encabezados, para la evidencia"""
    return docker("compose", "exec", "-T", "postgres", "sh", "-c",
                  'psql -X -P pager=off -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "$1"', "sh",
                  consulta)


def lista_sql(valores):
    for valor in valores:
        flujo.exigir(valor.replace("-", "").isalnum(), f"valor no permitido en una consulta: {valor}")
    return "(" + ",".join(f"'{valor}'" for valor in valores) + ")"


def salud(contenedor):
    return docker("inspect", "--format", "{{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{end}}",
                  contenedor)


def modo_de_pagos(contenedor):
    """modo_de_pagos lee solo TICKETERA_PAGOS_MODO del contenedor; las demás variables no se guardan ni se muestran"""
    variables = docker("inspect", "--format", "{{range .Config.Env}}{{println .}}{{end}}", contenedor)
    for linea in variables.splitlines():
        if linea.startswith("TICKETERA_PAGOS_MODO="):
            return linea.partition("=")[2]
    return "APROBAR"


def esperar(condicion, segundos, mensaje):
    limite = time.time() + segundos
    while not condicion():
        flujo.exigir(time.time() < limite, mensaje)
        time.sleep(1)
    return ahora()


def vigilar(de_la_corrida):
    """vigilar consulta PostgreSQL cada 20 ms dentro de su contenedor; termina cuando DISPARO órdenes dejan
    PENDIENTE_PAGO"""
    disparo = f"SELECT count(*) FROM ordenes.ordenes WHERE {de_la_corrida} AND estado <> 'PENDIENTE_PAGO'"
    ciclo = ('fin=$(( $(date +%s) + 90 )); '
             'until [ "$(psql -X -A -t -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "$1")" -ge "$2" ] 2>/dev/null; do '
             '[ "$(date +%s)" -ge "$fin" ] && exit 3; sleep 0.02; done')
    return subprocess.Popen(["docker", "compose", "exec", "-T", "postgres", "sh", "-c", ciclo, "sh", disparo,
                             str(DISPARO)], cwd=FASE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def registros_de(contenedor, desde, ordenes, correlaciones):
    """registros_de toma del monolito los registros JSON de esas órdenes desde el arranque, con los CAMPOS nada más"""
    proceso = subprocess.run(["docker", "logs", "--since", hora(desde), contenedor], capture_output=True, text=True,
                             timeout=120)
    lineas, conteo = [], {}
    for texto in (proceso.stdout + proceso.stderr).splitlines():
        try:
            registro = json.loads(texto)
        except ValueError:
            continue
        clave = f"{registro.get('message')} [{registro.get('operacion', '-')}]"
        conteo[clave] = conteo.get(clave, 0) + 1
        if registro.get("ordenId") in ordenes or registro.get("correlationId") in correlaciones:
            lineas.append(" ".join(f"{campo}={registro[campo]}" for campo in CAMPOS if campo in registro))
    resumen = [f"{veces:4d}  {clave}" for clave, veces in sorted(conteo.items(), key=lambda par: -par[1])]
    return lineas, resumen


def ejecutar(compras, carpeta, corrida):
    contenedor = docker("compose", "ps", "-q", "monolito")
    if not contenedor:
        raise flujo.Bloqueado("el monolito no está corriendo (docker compose up -d)")
    if salud(contenedor) != "running healthy":
        raise flujo.Bloqueado(f"el monolito no está sano: {salud(contenedor)}")
    modo = modo_de_pagos(contenedor)
    if modo != "APROBAR":
        raise flujo.Bloqueado(f"la pasarela está en {modo}; esta prueba usa APROBAR")
    libres = flujo.sql(f"SELECT asiento_id FROM inventario.asientos_evento WHERE evento_id = '{flujo.EVENTO}'"
                       f" AND estado = 'DISPONIBLE' ORDER BY asiento_id LIMIT {compras}").split()
    if len(libres) < compras:
        raise flujo.Bloqueado(f"hacen falta {compras} asientos DISPONIBLE y hay {len(libres)}"
                              " (en un entorno de prueba: pruebas/sembrar_asientos.sh)")
    lista_sql(libres)

    commit = subprocess.run(["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True, cwd=FASE)
    (carpeta / "parametros.txt").write_text("\n".join([
        f"corrida:      {corrida}",
        f"commit:       {commit.stdout.strip() or 'desconocido'}",
        f"comando:      pruebas/saga/reinicio_a_mitad.py {compras}",
        f"compras:      {compras} simultáneas, cada una con su asiento, su reserva y su clave de idempotencia",
        "usuario:      comprador1 (JWT de Keycloak; el token no se guarda)",
        f"evento:       {flujo.EVENTO}",
        f"pasarela:     {modo}",
        f"caída:        SIGKILL al contenedor del monolito en cuanto {DISPARO} órdenes de la corrida dejan"
        " PENDIENTE_PAGO",
        f"abajo:        {CAIDA} s, luego docker start",
    ]) + "\n")

    with tempfile.TemporaryDirectory() as temporal:
        token = flujo.token_de("comprador1", temporal)
        with concurrent.futures.ThreadPoolExecutor(max_workers=compras) as hilos:
            reservas = list(hilos.map(lambda asiento: flujo.reservar(token, asiento, str(uuid.uuid4())), libres))
            fallidas = [r.error.strip() for r in reservas if not r.ok]
            flujo.exigir(not fallidas, f"{len(fallidas)} reservas fallaron: {fallidas[:1]}")
            ids_reserva = [str(uuid.UUID(r.datos["reservaId"])) for r in reservas]
            de_la_corrida = f"reserva_id IN {lista_sql(ids_reserva)}"

            vigia = vigilar(de_la_corrida)
            inicio = ahora()
            pedidos = [hilos.submit(flujo.grpcurl, flujo.ORDENES, "CrearOrden",
                                    {"reserva_id": reserva, "clave_idempotencia": str(uuid.uuid4())}, token)
                       for reserva in ids_reserva]
            if vigia.wait(timeout=100) != 0:
                raise flujo.Bloqueado(f"menos de {DISPARO} órdenes de la corrida dejaron PENDIENTE_PAGO en 90 s")
            docker("kill", "--signal", "KILL", contenedor)
            caida = ahora()
            creadas = [pedido.result() for pedido in pedidos]

    sin_respuesta = sum(1 for creada in creadas if not creada.ok)
    detenidas = flujo.sql(f"SELECT orden_id FROM ordenes.ordenes WHERE {de_la_corrida}"
                          f" AND estado IN {INTERMEDIOS} ORDER BY actualizada_en").split()
    (carpeta / "antes_del_reinicio.txt").write_text("\n".join([
        f"primera CrearOrden:             {hora(inicio)}",
        f"SIGKILL al monolito:            {hora(caida)}",
        f"contenedor después del SIGKILL: {salud(contenedor)}",
        f"CrearOrden sin respuesta:       {sin_respuesta} de {compras} (la caída las cortó)",
        "",
        "Órdenes de la corrida por estado, con el monolito abajo:",
        tabla(f"SELECT estado, count(*) AS ordenes FROM ordenes.ordenes WHERE {de_la_corrida}"
              " GROUP BY estado ORDER BY estado"),
        "",
        "Órdenes en un paso intermedio (las que la caída dejó a la mitad):",
        tabla(f"SELECT orden_id, estado, actualizada_en FROM ordenes.ordenes WHERE {de_la_corrida}"
              f" AND estado IN {INTERMEDIOS} ORDER BY actualizada_en"),
        "",
        "Pagos y boletos de la corrida en ese momento:",
        tabla(f"SELECT 'pagos' AS tabla, estado, count(*) FROM pagos.pagos WHERE {de_la_corrida} GROUP BY estado"
              f" UNION ALL SELECT 'boletos', '-', count(*) FROM notificaciones.boletos WHERE {de_la_corrida}"),
    ]) + "\n")

    time.sleep(CAIDA)
    docker("start", contenedor)
    arranque = ahora()
    sano = esperar(lambda: salud(contenedor) == "running healthy", 180, "el monolito no quedó sano en 180 s")
    pendientes = f"SELECT count(*) FROM ordenes.ordenes WHERE {de_la_corrida} AND estado NOT IN {FINALES}"
    terminadas = esperar(lambda: flujo.sql(pendientes) == "0", ESPERA_FINAL,
                         f"quedan órdenes sin terminar {ESPERA_FINAL} s después del arranque")

    ordenes = flujo.sql(f"SELECT orden_id FROM ordenes.ordenes WHERE {de_la_corrida}").split()
    de_las_ordenes = f"orden_id IN {lista_sql(ordenes)}"
    n = len(ordenes)
    medidas = [
        ("órdenes creadas", n, compras - sin_respuesta),
        ("órdenes COMPLETADA", int(flujo.sql(f"SELECT count(*) FROM ordenes.ordenes WHERE {de_la_corrida}"
                                             " AND estado = 'COMPLETADA'")), n),
        ("pagos", flujo.contar("pagos.pagos", de_las_ordenes), n),
        ("pagos APROBADO", flujo.contar("pagos.pagos", f"{de_las_ordenes} AND estado = 'APROBADO'"), n),
        ("reservas CONFIRMADA", flujo.contar("inventario.reservas", f"{de_la_corrida} AND estado = 'CONFIRMADA'"), n),
        ("asientos VENDIDO", flujo.contar("inventario.asientos_evento",
                                          f"evento_id = '{flujo.EVENTO}' AND asiento_id IN {lista_sql(libres)}"
                                          " AND estado = 'VENDIDO'"), n),
        ("boletos", flujo.contar("notificaciones.boletos", de_las_ordenes), n),
        ("órdenes con pasos de más o repetidos", int(flujo.sql(
            f"SELECT count(*) FROM (SELECT orden_id FROM ordenes.saga_pasos WHERE {de_las_ordenes} GROUP BY orden_id"
            " HAVING count(*) <> 4 OR count(DISTINCT (desde, hacia)) <> count(*)) x")), 0),
        ("pasos con otra correlación", int(flujo.sql(
            "SELECT count(*) FROM ordenes.saga_pasos p JOIN ordenes.ordenes o USING (orden_id)"
            f" WHERE o.{de_la_corrida} AND p.correlation_id IS DISTINCT FROM o.correlation_id")), 0),
    ]
    (carpeta / "despues_del_reinicio.txt").write_text("\n".join([
        f"docker start:                 {hora(arranque)}",
        f"monolito sano:                {hora(sano)}",
        f"todas las órdenes terminadas: {hora(terminadas)} (visto por un sondeo de cada segundo)",
        "",
        *(f"{nombre + ':':38} {valor:>4}   (esperado {esperado})" for nombre, valor, esperado in medidas),
        "",
        "Órdenes de la corrida por estado:",
        tabla(f"SELECT estado, count(*) AS ordenes FROM ordenes.ordenes WHERE {de_la_corrida}"
              " GROUP BY estado ORDER BY estado"),
    ]) + "\n")
    malas = [f"{nombre}: {valor} (esperado {esperado})" for nombre, valor, esperado in medidas if valor != esperado]
    flujo.exigir(not malas, "\n".join(malas))
    if not detenidas:
        raise NoConcluyente("la caída no dejó ninguna orden en un paso intermedio; las órdenes terminaron bien,"
                            " pero hay que repetir la prueba")

    correlaciones = set(flujo.sql(f"SELECT correlation_id FROM ordenes.ordenes WHERE orden_id IN"
                                  f" {lista_sql(detenidas)}").split())
    lineas, resumen = registros_de(contenedor, arranque, set(detenidas), correlaciones)
    (carpeta / "pasos_de_las_detenidas.txt").write_text(tabla(
        "SELECT orden_id, desde, hacia, motivo, ocurrido_en, correlation_id FROM ordenes.saga_pasos"
        f" WHERE orden_id IN {lista_sql(detenidas)} ORDER BY orden_id, id") + "\n")
    (carpeta / "registros.txt").write_text("\n".join([
        f"Registros del monolito desde docker start ({hora(arranque)}) de las órdenes detenidas,",
        "buscados por ordenId o por su correlationId:",
        *lineas,
        "",
        "Todos los registros JSON desde el arranque, por mensaje y operación:",
        *resumen,
    ]) + "\n")

    return len(detenidas), n


def levantar_si_quedo_abajo():
    """levantar_si_quedo_abajo arranca el monolito si la prueba se cortó después del SIGKILL"""
    contenedor = subprocess.run(["docker", "compose", "ps", "-a", "-q", "monolito"], capture_output=True, text=True,
                                cwd=FASE).stdout.strip()
    if contenedor and salud(contenedor).startswith("exited"):
        docker("start", contenedor)


def main():
    if len(sys.argv) > 2 or (len(sys.argv) == 2 and not sys.argv[1].isdigit()):
        print(__doc__)
        sys.exit(2)
    compras = int(sys.argv[1]) if len(sys.argv) == 2 else 30
    corrida = f"reinicio-{ahora().strftime('%Y%m%dT%H%M%SZ')}"
    carpeta = FASE / "docs" / "evidencias" / "saga" / corrida
    carpeta.mkdir(parents=True)
    try:
        try:
            detenidas, ordenes = ejecutar(compras, carpeta, corrida)
        finally:
            levantar_si_quedo_abajo()
        texto, codigo = (f"{detenidas} órdenes quedaron a la mitad con el monolito abajo; las {ordenes} terminaron"
                         " COMPLETADA una sola vez\nRESULTADO: PASA"), 0
    except NoConcluyente as motivo:
        texto, codigo = f"{motivo}\nRESULTADO: NO CONCLUYENTE", 2
    except flujo.Bloqueado as motivo:
        texto, codigo = f"NO SE PUEDE EJECUTAR: {motivo}", 2
    except AssertionError as motivo:
        texto, codigo = f"{motivo}\nRESULTADO: FALLA", 1
    print(texto)
    print(f"Evidencia en {carpeta.relative_to(FASE)}")
    (carpeta / "resultado.txt").write_text(texto + "\n")
    sys.exit(codigo)


if __name__ == "__main__":
    main()
