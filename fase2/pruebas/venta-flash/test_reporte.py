#!/usr/bin/env python3
"""Pruebas del veredicto de la venta flash. Uso: python3 pruebas/venta-flash/test_reporte.py"""

import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path

import reporte

TIEMPOS = {"count": 100, "min": 1, "avg": 10, "med": 9, "p(90)": 20, "p(95)": 30, "p(99)": 60, "max": 90}

BASE = {
    "capacidad": 1000, "vendidos": 1000, "reservados": 0, "disponibles": 0, "reservas_creadas": 1000,
    "compradores_distintos": 50, "asientos_con_dos_duenos": 0, "ordenes_completadas": 1000, "ordenes_en_curso": 0,
    "boletos": 1000, "cobros_aprobados": 1000, "auditoria_inventario": 0, "auditoria_ordenes": 0,
    "diferencias_inventario_ordenes": 0,
}

MUESTRAS = """hora,vendidos,reservados,ordenes_en_curso,outbox_pendiente,replicas_deseadas,replicas_listas,cpu_pct
1000,0,0,0,0,2,2,5
1030,0,300,300,40,2,2,90
1060,900,100,100,20,5,3,180
1180,1000,0,0,0,5,5,70
"""

# SIN_REPLICAS son las mismas muestras con las tres columnas de Kubernetes vacías
SIN_REPLICAS = "\n".join([MUESTRAS.splitlines()[0]] + [
    ",".join(fila.split(",")[:5]) + ",,," for fila in MUESTRAS.splitlines()[1:]]) + "\n"


class PruebaDelVeredicto(unittest.TestCase):
    def corrida(self, base=None, k6=None, muestras=MUESTRAS, quitar=None, entorno="cluster"):
        """corrida escribe la evidencia de una venta correcta con los cambios pedidos y devuelve (código, reporte)"""
        metricas = {nombre: dict(TIEMPOS) for nombre in ("reservar_ms", "reservar_lograda_ms", "reservar_ocupado_ms")}
        metricas |= {"reservas_logradas": {"count": 1000}, "asientos_ocupados": {"count": 5000},
                     "compras_completadas": {"count": 1000}, "usuarios_en_venta": {"count": 500},
                     "reservar_sin_respuesta_valida": {"rate": 0}}
        metricas |= k6 or {}
        with tempfile.TemporaryDirectory() as temporal:
            carpeta = Path(temporal)
            (carpeta / "parametros.txt").write_text(f"corrida: flash-x\nentorno: {entorno}\n")
            (carpeta / "k6.json").write_text(json.dumps({
                "corrida": "flash-x", "vus": 500, "sostenido_s": 120, "objetivo_p95_ms": 250, "objetivo_p95_logradas_ms": 1000, "apertura": 1030,
                "metricas": metricas}))
            (carpeta / "base_de_datos.txt").write_text(
                "".join(f"{clave}: {valor}\n" for clave, valor in (BASE | (base or {})).items()))
            (carpeta / "muestras.csv").write_text(muestras)
            if quitar:
                (carpeta / quitar).unlink()
            with contextlib.redirect_stdout(io.StringIO()) as salida:
                codigo = reporte.main([str(carpeta)])
            escrito = carpeta / "reporte.md"
            return codigo, escrito.read_text() if escrito.exists() else salida.getvalue()

    def falla(self, esperado, **cambios):
        codigo, texto = self.corrida(**cambios)
        self.assertEqual(codigo, 1, texto)
        self.assertRegex(texto, rf"\| {esperado} \| \*\*FALLA\*\*")

    def test_una_venta_correcta_pasa(self):
        codigo, texto = self.corrida()
        self.assertEqual(codigo, 0, texto)
        self.assertNotIn("FALLA", texto)
        self.assertIn("de 2 a 5 réplicas", texto)

    def test_cualquier_senal_de_sobreventa_falla(self):
        for cambio in ({"vendidos": 1001}, {"asientos_con_dos_duenos": 1}, {"auditoria_inventario": 1},
                       {"auditoria_ordenes": 2}, {"diferencias_inventario_ordenes": 1}, {"boletos": 999},
                       {"cobros_aprobados": 1001}):
            with self.subTest(cambio):
                self.falla("Cero sobreventa", base=cambio)

    def test_sin_ventas_no_se_demuestra_nada(self):
        self.falla("Cero sobreventa", base={"vendidos": 0, "ordenes_completadas": 0, "boletos": 0, "cobros_aprobados": 0})

    def test_compras_en_curso_invalidan_la_auditoria(self):
        self.falla("Cero sobreventa", base={"ordenes_en_curso": 3})

    def test_p95_igual_al_objetivo_no_lo_cumple(self):
        self.falla("Objetivo de p95", k6={"reservar_ms": TIEMPOS | {"p(95)": 250}})

    def test_las_reservas_logradas_tambien_deben_cumplir(self):
        # Miles de rechazos rápidos no pueden tapar que las ventas fueron lentas
        self.falla("Objetivo de p95", k6={"reservar_lograda_ms": TIEMPOS | {"p(95)": 1000}})

    def test_faltan_usuarios(self):
        self.falla("Carga sostenida", k6={"usuarios_en_venta": {"count": 480}})

    def test_demasiadas_fallas_tecnicas(self):
        self.falla("Carga sostenida", k6={"reservar_sin_respuesta_valida": {"rate": 0.02}})

    def test_respuestas_invalidas(self):
        self.falla("Carga sostenida", k6={"respuestas_invalidas": {"count": 1}})

    def test_una_reserva_lograda_sin_boleto_falla(self):
        # La base puede quedar sana aunque un comprador se quede con el asiento apartado y sin boleto
        for cambio in ({"compras_completadas": {"count": 885}, "compras_no_completadas": {"count": 115}},
                       {"compras_completadas": {"count": 999}}):
            with self.subTest(cambio):
                self.falla("Compras completas", k6=cambio)

    def test_el_cliente_y_la_base_cuentan_lo_mismo(self):
        self.falla("Compras completas", base={"vendidos": 999, "ordenes_completadas": 999, "boletos": 999,
                                              "cobros_aprobados": 999})

    def test_el_hpa_no_escalo(self):
        self.falla("Escalado de Inventario", muestras="\n".join(MUESTRAS.splitlines()[:3]) + "\n")

    def test_en_compose_el_hpa_no_aplica(self):
        codigo, texto = self.corrida(muestras=SIN_REPLICAS, entorno="compose")
        self.assertEqual(codigo, 0, texto)
        self.assertIn("| Escalado de Inventario | NO APLICA", texto)

    def test_en_el_cluster_no_ver_replicas_es_una_falla(self):
        self.falla("Escalado de Inventario", muestras=SIN_REPLICAS)

    def test_sin_muestras_no_hay_veredicto(self):
        codigo, texto = self.corrida(muestras=MUESTRAS.splitlines()[0] + "\n")
        self.assertEqual(codigo, 2)
        self.assertIn("muestras.csv", texto)

    def test_si_falta_evidencia_no_hay_veredicto(self):
        for archivo in ("k6.json", "base_de_datos.txt", "muestras.csv"):
            with self.subTest(archivo):
                codigo, texto = self.corrida(quitar=archivo)
                self.assertEqual(codigo, 2)
                self.assertIn(archivo, texto)


if __name__ == "__main__":
    unittest.main()
