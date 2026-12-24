# falsos reúne los programas falsos de docker, curl, helm y kubectl para probar los scripts de entrega sin nube ni clúster

import json
import os
import pathlib
import shutil
import stat
import subprocess
import tempfile
import unittest

# RAIZ es la raíz del repositorio
RAIZ = pathlib.Path(__file__).resolve().parents[4]

# JENKINS es la carpeta de los scripts de entrega
JENKINS = RAIZ / "fase3" / "infra" / "jenkins"

# CURL_FALSO responde según las reglas de FALSO_CURL y anota cada llamada en FALSO_LLAMADAS
CURL_FALSO = r'''#!/usr/bin/env python3
import json, os, sys

args = sys.argv[1:]
entrada = sys.stdin.read() if "@-" in args else ""
salida = escribir = None
falla_http = False
cabeceras, datos, url = [], "", ""
i = 0
while i < len(args):
    a = args[i]
    if a in ("-o", "-w", "-H", "--data", "--max-time"):
        v = args[i + 1]
        i += 2
        if a == "-o":
            salida = v
        elif a == "-w":
            escribir = v
        elif a == "-H":
            cabeceras += entrada.splitlines() if v == "@-" else [v]
        elif a == "--data":
            datos = entrada if v == "@-" else v
        continue
    if a.startswith("-") and not a.startswith("--"):
        falla_http = falla_http or "f" in a
    elif not a.startswith("-"):
        url = a
    i += 1
reglas = json.load(open(os.environ["FALSO_CURL"]))
codigo, cuerpo = 404, ""
for parte, c, b in reglas:
    if parte in url:
        codigo, cuerpo = c, b
        break
with open(os.environ["FALSO_LLAMADAS"], "a") as f:
    f.write(json.dumps({"programa": "curl", "args": sys.argv[1:], "url": url, "cabeceras": cabeceras, "datos": datos}) + "\n")
if codigo == 0:
    if escribir:
        sys.stdout.write("000")
    sys.stderr.write("curl: (7) Failed to connect\n")
    sys.exit(7)
if falla_http and codigo >= 400:
    sys.stderr.write("curl: (22) The requested URL returned error: %d\n" % codigo)
    sys.exit(22)
if salida and salida != "/dev/null":
    open(salida, "w").write(cuerpo)
elif not salida:
    sys.stdout.write(cuerpo)
if escribir:
    sys.stdout.write(escribir.replace("%{http_code}", str(codigo)))
'''

# DOCKER_FALSO anota cada llamada y la entrada de login, y falla en los subcomandos de FALSO_DOCKER_FALLA
DOCKER_FALSO = r'''#!/usr/bin/env python3
import json, os, sys

args = sys.argv[1:]
entrada = sys.stdin.read() if "--password-stdin" in args else ""
with open(os.environ["FALSO_LLAMADAS"], "a") as f:
    f.write(json.dumps({"programa": "docker", "args": args, "entrada": entrada}) + "\n")
if args and args[0] in os.environ.get("FALSO_DOCKER_FALLA", "").split():
    sys.stderr.write("error falso de docker %s\n" % args[0])
    sys.exit(1)
'''

# HELM_FALSO simula releases guardados en FALSO_HELM y falla según FALSO_HELM_FALLA
HELM_FALSO = r'''#!/usr/bin/env python3
import json, os, sys

args = sys.argv[1:]
archivo = os.environ["FALSO_HELM"]
estado = json.load(open(archivo))
archivos = {}
for i, a in enumerate(args[:-1]):
    if a in ("-f", "--set-file"):
        ruta = args[i + 1].split("=", 1)[-1]
        if os.path.isfile(ruta):
            archivos[args[i + 1]] = open(ruta).read()
with open(os.environ["FALSO_LLAMADAS"], "a") as f:
    f.write(json.dumps({"programa": "helm", "args": args, "archivos": archivos}) + "\n")

def opcion(nombre):
    return args[args.index(nombre) + 1] if nombre in args else None

def fallar(mensaje, codigo=1):
    sys.stderr.write(mensaje + "\n")
    sys.exit(codigo)

def guardar():
    json.dump(estado, open(archivo, "w"))

fallas = os.environ.get("FALSO_HELM_FALLA", "").split()
con_valor = ("-n", "-f", "--set", "--set-file", "--timeout", "--history-max", "--max", "-o", "--api-versions",
             "--repo", "--version")
posicionales, i = [], 0
while i < len(args):
    if args[i] in con_valor:
        i += 2
        continue
    if not args[i].startswith("-"):
        posicionales.append(args[i])
    i += 1
comando = posicionales[0]
if comando in ("dependency", "lint", "template"):
    sys.exit(0)
release = posicionales[1]
clave = (opcion("-n") or "default") + "/" + release
if "history" + ":" + release in fallas:
    fallar("Error: Kubernetes cluster unreachable: connection refused")
if comando == "history":
    if clave not in estado:
        fallar("Error: release: not found")
    filas = [{"revision": r["revision"], "updated": "2026-12-01T00:00:00Z", "status": r["status"],
              "chart": "x-0.1.0", "description": "x"} for r in estado[clave]]
    print(json.dumps(filas, separators=(",", ":")))
    sys.exit(0)
if comando == "upgrade":
    revisiones = estado.setdefault(clave, [])
    fallo = "upgrade:" + release in fallas
    for r in revisiones:
        if r["status"] == "deployed" and not fallo:
            r["status"] = "superseded"
    revisiones.append({"revision": len(revisiones) + 1, "status": "failed" if fallo else "deployed"})
    guardar()
    if fallo:
        fallar("Error: UPGRADE FAILED: context deadline exceeded")
    sys.exit(0)
if comando == "rollback":
    revisiones = estado[clave]
    for r in revisiones:
        if r["status"] == "deployed":
            r["status"] = "superseded"
    revisiones.append({"revision": len(revisiones) + 1, "status": "deployed", "desde": int(posicionales[2])})
    guardar()
    if "rollback:" + release in fallas:
        fallar("Error: rollback falso")
    sys.exit(0)
fallar("comando de helm no simulado: %s" % comando, 2)
'''


# KUBECTL_FALSO anota cada llamada con su entrada y responde get secret según FALSO_KUBECTL_SECRETOS
KUBECTL_FALSO = r'''#!/usr/bin/env python3
import json, os, sys

args = sys.argv[1:]
entrada = sys.stdin.read() if args[-2:] == ["-f", "-"] else ""
with open(os.environ["FALSO_LLAMADAS"], "a") as f:
    f.write(json.dumps({"programa": "kubectl", "args": args, "entrada": entrada}) + "\n")
if "get" in args and "secret" in args:
    sys.exit(0 if args[-1] in os.environ.get("FALSO_KUBECTL_SECRETOS", "").split() else 1)
if "get" in args and "namespace" in args and os.environ.get("FALSO_KUBECTL_SIN_NAMESPACES"):
    sys.stderr.write("Error from server (NotFound): namespaces \"aplicacion\" not found\n")
    sys.exit(1)
'''


# Entorno prepara una carpeta temporal con los programas falsos y corre los scripts de entrega con ellos
class Entorno(unittest.TestCase):

    # setUp crea la carpeta temporal, los programas falsos y el token proyectado de prueba
    def setUp(self):
        self.tmp = pathlib.Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.bin = self.tmp / "bin"
        self.bin.mkdir()
        for nombre, codigo in (("curl", CURL_FALSO), ("docker", DOCKER_FALSO), ("helm", HELM_FALSO),
                               ("kubectl", KUBECTL_FALSO)):
            ruta = self.bin / nombre
            ruta.write_text(codigo)
            ruta.chmod(ruta.stat().st_mode | stat.S_IXUSR)
        self.llamadas = self.tmp / "llamadas.jsonl"
        self.llamadas.write_text("")
        self.estado = self.tmp / "estado"
        self.token_k8s = self.tmp / "token-k8s"
        self.token_k8s.write_text("token-de-kubernetes")
        self.reglas_curl([])
        self.releases({})

    # reglas_curl fija las respuestas del curl falso: lista de (parte de la URL, código, cuerpo)
    def reglas_curl(self, reglas):
        (self.tmp / "curl.json").write_text(json.dumps(reglas))

    # releases fija el estado inicial del helm falso
    def releases(self, estado):
        (self.tmp / "helm.json").write_text(json.dumps(estado))

    # estado_helm devuelve los releases tal como los dejó el helm falso
    def estado_helm(self):
        return json.loads((self.tmp / "helm.json").read_text())

    # entorno arma las variables de un script con los programas falsos primero en el PATH
    def entorno(self, **extra):
        base = {
            "PATH": "%s:%s" % (self.bin, os.environ.get("PATH", "/usr/bin:/bin")),
            "HOME": str(self.tmp),
            "FALSO_CURL": str(self.tmp / "curl.json"),
            "FALSO_HELM": str(self.tmp / "helm.json"),
            "FALSO_LLAMADAS": str(self.llamadas),
            "ESTADO": str(self.estado),
            "TOKEN_K8S": str(self.token_k8s),
        }
        base.update({k: str(v) for k, v in extra.items()})
        return base

    # correr ejecuta un script de entrega y devuelve el proceso terminado
    def correr(self, script, *args, **extra):
        return subprocess.run([str(JENKINS / script), *args], env=self.entorno(**extra), cwd=str(self.tmp),
                              capture_output=True, text=True, timeout=60)

    # llamadas_de devuelve las llamadas a los programas falsos, opcionalmente de uno solo
    def llamadas_de(self, programa=None):
        filas = [json.loads(l) for l in self.llamadas.read_text().splitlines() if l]
        return [f for f in filas if programa is None or f["programa"] == programa]

    # assertExito falla mostrando la salida del script si terminó con error
    def assertExito(self, proceso):
        self.assertEqual(proceso.returncode, 0, "salida:\n%s\nerrores:\n%s" % (proceso.stdout, proceso.stderr))
