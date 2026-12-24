# falsos reúne kubectl y helm falsos para probar instalar.sh sin clúster, sobre una copia de esta carpeta

import json
import os
import pathlib
import shutil
import stat
import subprocess
import tempfile
import unittest

# OBSERVABILIDAD es la carpeta real del stack, que cada prueba copia
OBSERVABILIDAD = pathlib.Path(__file__).resolve().parents[1]

# OPCIONALES son las carpetas que instalar.sh aplica solo si existen
OPCIONALES = ("reglas", "alertmanager", "dashboards", "ensayo")

# KUBECTL_FALSO anota cada llamada con su entrada; get secret responde según FALSO_KUBECTL_SECRETOS
KUBECTL_FALSO = r'''#!/usr/bin/env python3
import json, os, sys

args = sys.argv[1:]
entrada = sys.stdin.read() if args[-2:] == ["-f", "-"] else ""
with open(os.environ["FALSO_LLAMADAS"], "a") as f:
    f.write(json.dumps({"programa": "kubectl", "args": args, "entrada": entrada}) + "\n")
if "get" in args and "secret" in args:
    sys.exit(0 if args[-1] in os.environ.get("FALSO_KUBECTL_SECRETOS", "").split() else 1)
if "get" in args and "namespace" in args and os.environ.get("FALSO_KUBECTL_SIN_NAMESPACE"):
    sys.stderr.write("Error from server (NotFound): namespaces \"observabilidad\" not found\n")
    sys.exit(1)
if "create" in args and "--dry-run=client" in args:
    print("apiVersion: v1\nkind: ConfigMap")
'''

# HELM_FALSO anota cada llamada con el contenido de los archivos -f y falla en los releases de FALSO_HELM_FALLA
HELM_FALSO = r'''#!/usr/bin/env python3
import json, os, sys

args = sys.argv[1:]
archivos = {}
for i, a in enumerate(args[:-1]):
    if a == "-f" and os.path.isfile(args[i + 1]):
        archivos[args[i + 1]] = open(args[i + 1]).read()
with open(os.environ["FALSO_LLAMADAS"], "a") as f:
    f.write(json.dumps({"programa": "helm", "args": args, "archivos": archivos}) + "\n")
if len(args) > 2 and args[2] in os.environ.get("FALSO_HELM_FALLA", "").split():
    sys.stderr.write("Error: UPGRADE FAILED: context deadline exceeded\n")
    sys.exit(1)
'''


# Entorno copia la carpeta del stack a una raíz temporal y corre instalar.sh con los programas falsos
class Entorno(unittest.TestCase):

    # setUp arma la raíz temporal sin las carpetas opcionales y deja los programas falsos en bin
    def setUp(self):
        self.tmp = pathlib.Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.dir = self.tmp / "repo" / "fase3" / "infra" / "observabilidad"
        shutil.copytree(OBSERVABILIDAD, self.dir, ignore=shutil.ignore_patterns(
            "observabilidad.env", "__pycache__", *OPCIONALES))
        self.bin = self.tmp / "bin"
        self.bin.mkdir()
        for nombre, codigo in (("kubectl", KUBECTL_FALSO), ("helm", HELM_FALSO)):
            ruta = self.bin / nombre
            ruta.write_text(codigo)
            ruta.chmod(ruta.stat().st_mode | stat.S_IXUSR)
        self.llamadas = self.tmp / "llamadas.jsonl"
        self.llamadas.write_text("")

    # entorno arma las variables del script con los programas falsos primero en el PATH y un TMPDIR propio
    def entorno(self, **extra):
        temporal = self.tmp / "temporal"
        temporal.mkdir(exist_ok=True)
        base = {
            "PATH": "%s:%s" % (self.bin, os.environ.get("PATH", "/usr/bin:/bin")),
            "HOME": str(self.tmp),
            "TMPDIR": str(temporal),
            "FALSO_LLAMADAS": str(self.llamadas),
        }
        base.update({k: str(v) for k, v in extra.items()})
        return base

    # correr ejecuta instalar.sh de la copia y devuelve el proceso terminado
    def correr(self, *args, **extra):
        return subprocess.run([str(self.dir / "instalar.sh"), *args], env=self.entorno(**extra), cwd=str(self.tmp),
                              capture_output=True, text=True, timeout=60)

    # llamadas_de devuelve las llamadas a los programas falsos, opcionalmente de uno solo
    def llamadas_de(self, programa=None):
        filas = [json.loads(l) for l in self.llamadas.read_text().splitlines() if l]
        return [f for f in filas if programa is None or f["programa"] == programa]

    # assertExito falla mostrando la salida del script si terminó con error
    def assertExito(self, proceso):
        self.assertEqual(proceso.returncode, 0, "salida:\n%s\nerrores:\n%s" % (proceso.stdout, proceso.stderr))
