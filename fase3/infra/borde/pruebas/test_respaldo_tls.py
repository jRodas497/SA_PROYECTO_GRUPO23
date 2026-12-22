"""Pruebas de respaldo-tls.sh (T14) con un kubectl falso: no usan clúster ni certificados reales.

Uso: python3 -m unittest discover -s fase3/infra/borde/pruebas
Necesita bash y python3.
"""

import base64
import json
import os
import pathlib
import stat
import subprocess
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parent.parent / "respaldo-tls.sh"
LLAVE = base64.b64encode(b"-----BEGIN EC PRIVATE KEY-----\nllave-de-prueba\n-----END EC PRIVATE KEY-----\n").decode()
CERT = base64.b64encode(b"-----BEGIN CERTIFICATE-----\ncertificado-de-prueba\n-----END CERTIFICATE-----\n").decode()

# Lo que devuelve kubectl get secret -o json para un Secret emitido por cert-manager
SECRETO = {
    "apiVersion": "v1",
    "kind": "Secret",
    "type": "kubernetes.io/tls",
    "metadata": {
        "name": "ticketera-tls",
        "namespace": "borde",
        "uid": "0b1c2d3e-0000-4000-8000-000000000001",
        "resourceVersion": "4242",
        "creationTimestamp": "2026-12-26T10:00:00Z",
        "managedFields": [{"manager": "cert-manager-certificates-issuing", "operation": "Update"}],
        "labels": {"controller.cert-manager.io/fao": "true", "ticketera.io/gestion": "borde"},
        "annotations": {
            "cert-manager.io/certificate-name": "ticketera-tls",
            "cert-manager.io/issuer-kind": "ClusterIssuer",
            "cert-manager.io/issuer-name": "letsencrypt-produccion",
            "cert-manager.io/alt-names": "auth.203-0-113-30.sslip.io,ticketera.203-0-113-30.sslip.io",
        },
    },
    "data": {"tls.crt": CERT, "tls.key": LLAVE, "ca.crt": ""},
}

# kubectl falso: registra cada llamada (argumentos y entrada) y responde según el subcomando
KUBECTL_FALSO = r"""#!/usr/bin/env python3
import json, os, sys
args = sys.argv[1:]
entrada = sys.stdin.read() if "-" in args else ""
with open(os.environ["FALSO_REGISTRO"], "a") as f:
    f.write(json.dumps({"args": args, "entrada": entrada}) + "\n")
if args[:2] == ["get", "secret"]:
    ruta = os.environ.get("FALSO_SECRETO", "")
    if not ruta:
        print('Error from server (NotFound): secrets "%s" not found' % args[2], file=sys.stderr)
        sys.exit(1)
    print(open(ruta).read())
elif args[:1] == ["apply"]:
    print("secret/ticketera-tls serverside-applied")
else:
    print("kubectl falso: subcomando no previsto %s" % args, file=sys.stderr)
    sys.exit(9)
"""


class RespaldoTls(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        base = pathlib.Path(self.dir.name)
        bin_dir = base / "bin"
        bin_dir.mkdir()
        kubectl = bin_dir / "kubectl"
        kubectl.write_text(KUBECTL_FALSO)
        kubectl.chmod(0o755)
        self.registro = base / "registro.jsonl"
        self.registro.write_text("")
        self.secreto = base / "secreto.json"
        self.secreto.write_text(json.dumps(SECRETO))
        self.respaldo = base / "respaldo" / "ticketera-tls.json"
        self.entorno = {
            "PATH": f"{bin_dir}:{os.environ['PATH']}",
            "FALSO_REGISTRO": str(self.registro),
            "FALSO_SECRETO": str(self.secreto),
        }

    def tearDown(self):
        self.dir.cleanup()

    def ejecutar(self, *args, **extra):
        return subprocess.run(
            ["bash", str(SCRIPT), *args],
            env={**self.entorno, **extra},
            capture_output=True,
            text=True,
            timeout=30,
        )

    def llamadas(self):
        return [json.loads(linea) for linea in self.registro.read_text().splitlines()]

    def test_guardar_deja_solo_lo_necesario_para_restaurar(self):
        r = self.ejecutar("guardar", str(self.respaldo))
        self.assertEqual(r.returncode, 0, r.stderr)
        guardado = json.loads(self.respaldo.read_text())
        self.assertEqual(guardado["kind"], "Secret")
        self.assertEqual(guardado["type"], "kubernetes.io/tls")
        self.assertEqual(guardado["data"], SECRETO["data"])
        self.assertEqual(set(guardado["metadata"]), {"name", "namespace", "labels", "annotations"})
        # Las anotaciones de cert-manager dicen qué emisor lo firmó: sin ellas, cert-manager emitiría otro
        self.assertEqual(guardado["metadata"]["annotations"], SECRETO["metadata"]["annotations"])
        self.assertEqual(guardado["metadata"]["labels"], SECRETO["metadata"]["labels"])
        self.assertEqual(self.llamadas()[0]["args"], ["get", "secret", "ticketera-tls", "-n", "borde", "-o", "json"])

    def test_guardar_protege_la_llave_privada(self):
        r = self.ejecutar("guardar", str(self.respaldo))
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(stat.S_IMODE(self.respaldo.stat().st_mode), 0o600)
        self.assertEqual(stat.S_IMODE(self.respaldo.parent.stat().st_mode), 0o700)
        self.assertNotIn(LLAVE, r.stdout + r.stderr)

    def test_guardar_usa_namespace_y_nombre_de_las_variables(self):
        r = self.ejecutar("guardar", str(self.respaldo), TLS_NAMESPACE="otro", TLS_SECRETO="sitio-tls")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(self.llamadas()[0]["args"], ["get", "secret", "sitio-tls", "-n", "otro", "-o", "json"])

    def test_guardar_falla_si_el_secret_no_existe(self):
        r = self.ejecutar("guardar", str(self.respaldo), FALSO_SECRETO="")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("NotFound", r.stderr)
        self.assertFalse(self.respaldo.exists())

    def test_guardar_rechaza_un_secret_que_no_es_tls(self):
        otro = dict(SECRETO, type="Opaque", data={"clave": "dmFsb3I="})
        self.secreto.write_text(json.dumps(otro))
        r = self.ejecutar("guardar", str(self.respaldo))
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("kubernetes.io/tls", r.stderr)
        self.assertFalse(self.respaldo.exists())

    def test_restaurar_aplica_el_respaldo_del_lado_del_servidor(self):
        self.assertEqual(self.ejecutar("guardar", str(self.respaldo)).returncode, 0)
        r = self.ejecutar("restaurar", str(self.respaldo))
        self.assertEqual(r.returncode, 0, r.stderr)
        aplicar = self.llamadas()[-1]
        self.assertEqual(
            aplicar["args"],
            ["apply", "--server-side", "--force-conflicts", "--field-manager=respaldo-tls", "-f", "-"],
        )
        self.assertEqual(json.loads(aplicar["entrada"]), json.loads(self.respaldo.read_text()))
        self.assertNotIn(LLAVE, r.stdout + r.stderr)

    def test_restaurar_rechaza_un_archivo_que_no_es_un_secret_tls(self):
        malo = pathlib.Path(self.dir.name) / "malo.json"
        malo.write_text(json.dumps({"kind": "ConfigMap", "metadata": {"name": "x"}, "data": {}}))
        r = self.ejecutar("restaurar", str(malo))
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("kubernetes.io/tls", r.stderr)
        self.assertEqual(self.llamadas(), [])

    def test_restaurar_falla_sin_archivo(self):
        r = self.ejecutar("restaurar", str(self.respaldo))
        self.assertNotEqual(r.returncode, 0)
        self.assertIn(str(self.respaldo), r.stderr)
        self.assertEqual(self.llamadas(), [])

    def test_subcomando_desconocido_muestra_el_uso(self):
        r = self.ejecutar("borrar")
        self.assertEqual(r.returncode, 2)
        self.assertIn("Uso:", r.stderr)


if __name__ == "__main__":
    unittest.main()
