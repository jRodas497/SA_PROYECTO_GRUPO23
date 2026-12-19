#!/usr/bin/env python3
"""Arma el reporte de una venta flash a partir de su carpeta de evidencia y da el veredicto.

Uso: pruebas/venta-flash/reporte.py CARPETA_DE_EVIDENCIA
Lee parametros.txt, k6.json, base_de_datos.txt y muestras.csv, que deja ejecutar.sh, y escribe reporte.md al lado.
Se puede repetir sobre una corrida vieja: no llama a ningún servicio.
Códigos de salida: 0 pasa, 1 falla, 2 falta evidencia.
"""

import csv
import json
import sys
from pathlib import Path

PASA, FALLA, NO_APLICA = "PASA", "**FALLA**", "NO APLICA"

# TASA_MAXIMA es la parte de llamadas a ReservarAsiento que puede quedar sin respuesta válida (ADR-012)
TASA_MAXIMA = 0.01


# leer_pares devuelve las líneas "clave: valor" de un archivo
def leer_pares(archivo):
    return {clave.strip(): valor.strip() for clave, separador, valor in
            (linea.partition(":") for linea in archivo.read_text(encoding="utf-8").splitlines()) if separador}


# valor lee un número de k6; un contador que nunca se usó no aparece y vale 0
def valor(metricas, nombre, campo="count"):
    return metricas.get(nombre, {}).get(campo, 0)


# sobreventa exige ventas reales, terminadas, sin filas en las auditorías y con las cuentas de los tres dueños iguales
def sobreventa(base):
    cuentas = {base[c] for c in ("vendidos", "ordenes_completadas", "boletos", "cobros_aprobados")}
    limpia = all(base[c] == 0 for c in ("asientos_con_dos_duenos", "auditoria_inventario", "auditoria_ordenes",
                                        "diferencias_inventario_ordenes", "ordenes_en_curso"))
    bien = limpia and 0 < base["vendidos"] <= base["capacidad"] and len(cuentas) == 1
    return PASA if bien else FALLA, (
        f"{base['vendidos']} vendidos de {base['capacidad']}, con {base['ordenes_completadas']} órdenes completadas, "
        f"{base['cobros_aprobados']} cobros y {base['boletos']} boletos; {base['asientos_con_dos_duenos']} asientos con dos dueños, "
        f"{base['auditoria_inventario'] + base['auditoria_ordenes']} filas en las auditorías, "
        f"{base['ordenes_en_curso']} compras sin terminar")


# latencia exige los dos objetivos: miles de rechazos rápidos no pueden tapar que las ventas fueron lentas
def latencia(k6):
    metricas, objetivo, objetivo_logradas = k6["metricas"], k6["objetivo_p95_ms"], k6["objetivo_p95_logradas_ms"]
    todas, logradas = (valor(metricas, m, "p(95)") for m in ("reservar_ms", "reservar_lograda_ms"))
    medidas = min(valor(metricas, m) for m in ("reservar_ms", "reservar_lograda_ms"))
    bien = medidas > 0 and todas < objetivo and logradas < objetivo_logradas
    return PASA if bien else FALLA, (f"{todas:.0f} ms en las respuestas válidas (objetivo: menos de {objetivo}) y "
                                     f"{logradas:.0f} ms en las reservas logradas (objetivo: menos de {objetivo_logradas})")


# compras exige que cada reserva lograda termine en boleto y que el cliente y la base cuenten lo mismo
def compras(k6, base):
    metricas = k6["metricas"]
    logradas, completadas = valor(metricas, "reservas_logradas"), valor(metricas, "compras_completadas")
    perdidas = valor(metricas, "compras_no_completadas")
    bien = logradas > 0 and logradas == completadas == base["vendidos"] and perdidas == 0
    return PASA if bien else FALLA, (f"{completadas} de {logradas} reservas logradas terminaron en boleto, "
                                     f"{perdidas} se quedaron sin terminar; la base tiene {base['vendidos']} vendidos")


# carga comprueba que la prueba fue la pedida: todos los usuarios, con identidad válida y casi sin fallas técnicas
def carga(k6):
    metricas = k6["metricas"]
    usuarios, invalidas = valor(metricas, "usuarios_en_venta"), valor(metricas, "respuestas_invalidas")
    tasa = valor(metricas, "reservar_sin_respuesta_valida", "rate")
    bien = usuarios == k6["vus"] and invalidas == 0 and tasa <= TASA_MAXIMA
    return PASA if bien else FALLA, (
        f"{usuarios} de {k6['vus']} usuarios durante {k6['sostenido_s']} s, {tasa:.2%} de reservas sin respuesta válida, "
        f"{invalidas} respuestas inválidas")


# escalado compara las réplicas listas antes de abrir la venta con el máximo de después
def escalado(k6, muestras, entorno):
    listas = [(float(m["hora"]), int(m["replicas_listas"])) for m in muestras if m["replicas_listas"]]
    if entorno == "compose":
        return NO_APLICA, "Compose no tiene HPA"
    if not listas:
        return FALLA, "ninguna muestra tiene las réplicas"
    antes = [n for hora, n in listas if hora <= k6["apertura"]] or [listas[0][1]]
    maximo = max(n for _, n in listas)
    if maximo <= antes[-1]:
        return FALLA, f"se quedó en {maximo} réplicas"
    cuando = next(hora for hora, n in listas if n > antes[-1]) - k6["apertura"]
    return PASA, f"de {antes[-1]} a {maximo} réplicas; la primera nueva quedó lista {cuando:.0f} s después de abrir"


# tabla arma una tabla de Markdown
def tabla(titulos, filas):
    return "\n".join("| " + " | ".join(map(str, fila)) + " |" for fila in [titulos, ["---"] * len(titulos), *filas])


def redactar(parametros, k6, base, muestras, veredictos):
    metricas = k6["metricas"]
    latencias = [(nombre, valor(metricas, m), *(f"{valor(metricas, m, p):.0f}" for p in ("med", "p(95)", "p(99)", "max")))
                 for nombre, m in (("**ReservarAsiento, respuestas válidas**", "reservar_ms"),
                                   ("— reservas logradas", "reservar_lograda_ms"),
                                   ("— asiento ya ocupado", "reservar_ocupado_ms"),
                                   ("— fallidas (fuera del objetivo)", "reservar_fallida_ms"),
                                   ("ObtenerDisponibilidad", "mapa_ms"), ("CrearOrden", "crear_orden_ms"),
                                   ("Compra completa, hasta el boleto", "compra_completa_ms"))]
    por_segundo = valor(metricas, "reservar_ms") / k6["sostenido_s"]
    conteos = [(texto, valor(metricas, m)) for texto, m in (
        ("Reservas logradas", "reservas_logradas"), ("Rechazos por asiento ocupado", "asientos_ocupados"),
        ("Rechazos por saturación", "rechazos_por_saturacion"), ("Errores técnicos", "errores_tecnicos"),
        ("Reintentos con la misma clave", "reintentos"), ("Compras completadas", "compras_completadas"),
        ("Compras no completadas", "compras_no_completadas"))]
    linea = [(f"{float(m['hora']) - k6['apertura']:.0f}", *list(m.values())[1:]) for m in muestras]
    return "\n\n".join([
        f"# Reporte de la venta flash `{k6['corrida']}`",
        tabla(["Qué se comprueba", "Resultado", "Detalle"], [(nombre, *v) for nombre, v in veredictos.items()]),
        "## Parámetros", tabla(["Parámetro", "Valor"], parametros.items()),
        "## Latencia vista por el cliente, en milisegundos", tabla(["Llamada", "Cantidad", "p50", "p95", "p99", "Máximo"], latencias),
        f"Con la venta abierta se atendieron {por_segundo:.0f} respuestas válidas de `ReservarAsiento` por segundo.",
        "## Qué recibieron los compradores", tabla(["Respuesta", "Cantidad"], conteos),
        "## Estado final en las bases de datos", tabla(["Dato", "Valor"], base.items()),
        "## Evolución", "El segundo 0 es la apertura de la venta. Las réplicas son las de Inventario.",
        tabla(["Segundo", *list(muestras[0])[1:]], linea)]) + "\n"


def main(argumentos):
    if len(argumentos) != 1:
        print(__doc__)
        return 2
    carpeta = Path(argumentos[0])
    try:
        parametros = leer_pares(carpeta / "parametros.txt")
        k6 = json.loads((carpeta / "k6.json").read_text(encoding="utf-8"))
        base = {clave: int(v) for clave, v in leer_pares(carpeta / "base_de_datos.txt").items()}
        with (carpeta / "muestras.csv").open(encoding="utf-8") as archivo:
            muestras = list(csv.DictReader(archivo))
        if not muestras:
            raise ValueError("muestras.csv no tiene ninguna muestra")
        veredictos = {"Cero sobreventa": sobreventa(base), "Compras completas": compras(k6, base),
                      "Objetivo de p95": latencia(k6),
                      "Carga sostenida": carga(k6), "Escalado de Inventario": escalado(k6, muestras, parametros["entorno"])}
    except (OSError, ValueError, KeyError) as error:
        print(f"FALTA EVIDENCIA: {type(error).__name__} {error}")
        return 2
    (carpeta / "reporte.md").write_text(redactar(parametros, k6, base, muestras, veredictos), encoding="utf-8")
    for nombre, (resultado, detalle) in veredictos.items():
        print(f"{resultado.strip('*'):10} {nombre}: {detalle}")
    return 1 if FALLA in (resultado for resultado, _ in veredictos.values()) else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
