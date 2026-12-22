"""Pruebas de secretos.sh (T13) con un kubectl falso: no usan clúster.

Uso: python3 -m unittest discover -s fase3/infra/dependencias/pruebas
Necesita bash, base64 y python3.
"""

import base64
import json
import os
import pathlib
import stat
import subprocess
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parent.parent / "secretos.sh"

# kubectl falso: guarda los Secrets en un JSON y anota cada llamada (argv) para revisar que no lleve contraseñas
KUBECTL = r"""#!/usr/bin/env python3
import base64, json, os, sys
estado = os.environ["ESTADO"]
datos = json.load(open(estado))
datos["llamadas"].append(sys.argv[1:])
args = sys.argv[1:]
ns = args[args.index("-n") + 1] if "-n" in args else None
def guardar():
    json.dump(datos, open(estado, "w"))
if "get" in args:
    nombre = args[args.index("secret") + 1]
    s = datos["secretos"].get(f"{ns}/{nombre}")
    guardar()
    if s is None:
        sys.exit(1)
    salida = [a for a in args if a.startswith("jsonpath=")]
    if salida:
        print(s["data"]["password"], end="")
    sys.exit(0)
if args[:2] == ["apply", "-f"]:
    texto = sys.stdin.read()
    lineas = dict(l.strip().split(": ", 1) for l in texto.splitlines() if ": " in l and not l.endswith(":"))
    clave = f'{lineas["namespace"]}/{lineas["name"]}'
    datos["secretos"][clave] = {"type": lineas["type"], "reload": lineas.get("cnpg.io/reload"),
                                "data": {"username": lineas["username"], "password": lineas["password"]}}
    guardar()
    sys.exit(0)
sys.exit(2)
"""


def b64(texto):
    return base64.b64encode(texto.encode()).decode()


class Secretos(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        d = pathlib.Path(self.tmp.name)
        (d / "bin").mkdir()
        kubectl = d / "bin" / "kubectl"
        kubectl.write_text(KUBECTL)
        kubectl.chmod(kubectl.stat().st_mode | stat.S_IEXEC)
        self.fase2 = d / "crear-secretos.sh"
        self.fase2.write_text(f'#!/usr/bin/env bash\necho llamado > "{d}/fase2-llamado"\n')
        self.estado = d / "estado.json"
        self.dir = d

    def tearDown(self):
        self.tmp.cleanup()

    def correr(self, secretos=None):
        self.estado.write_text(json.dumps({"secretos": secretos or {}, "llamadas": []}))
        env = dict(os.environ, PATH=f"{self.dir / 'bin'}:{os.environ['PATH']}", ESTADO=str(self.estado))
        r = subprocess.run(["bash", str(SCRIPT), str(self.fase2)], env=env, capture_output=True, text=True)
        self.assertEqual(r.returncode, 0, r.stderr)
        return r.stdout, json.loads(self.estado.read_text())

    def test_corre_el_script_de_la_fase2(self):
        self.correr()
        self.assertTrue((self.dir / "fase2-llamado").exists())

    def test_sin_secretos_crea_los_dos_con_la_misma_clave(self):
        salida, estado = self.correr()
        d, p = estado["secretos"]["datos/mlflow-bd"], estado["secretos"]["plataforma/mlflow-bd"]
        self.assertEqual(d["data"], p["data"])
        self.assertEqual(base64.b64decode(d["data"]["username"]).decode(), "mlflow")
        self.assertGreaterEqual(len(base64.b64decode(d["data"]["password"])), 20)
        self.assertEqual(d["type"], "kubernetes.io/basic-auth")
        self.assertEqual(d["reload"], '"true"')
        self.assertEqual(salida.count("aplicado"), 2)

    def test_copia_la_clave_que_ya_tiene_datos(self):
        existente = {"datos/mlflow-bd": {"data": {"username": b64("mlflow"), "password": b64("clave-existente")}}}
        salida, estado = self.correr(existente)
        self.assertEqual(base64.b64decode(estado["secretos"]["plataforma/mlflow-bd"]["data"]["password"]).decode(),
                         "clave-existente")
        self.assertIn("datos/mlflow-bd ya existe", salida)

    def test_no_toca_los_existentes(self):
        existentes = {f"{ns}/mlflow-bd": {"data": {"username": b64("mlflow"), "password": b64("x")}}
                      for ns in ("datos", "plataforma")}
        salida, estado = self.correr(existentes)
        self.assertNotIn("aplicado", salida)
        self.assertFalse([a for a in estado["llamadas"] if a[:1] == ["apply"]])

    def test_la_clave_no_pasa_por_la_linea_de_comandos(self):
        _, estado = self.correr()
        clave = base64.b64decode(estado["secretos"]["datos/mlflow-bd"]["data"]["password"]).decode()
        for llamada in estado["llamadas"]:
            self.assertFalse([a for a in llamada if clave in a or b64(clave) in a], llamada)


if __name__ == "__main__":
    unittest.main()
