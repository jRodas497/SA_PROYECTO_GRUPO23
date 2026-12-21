"""Pruebas de token-registro.sh (T12) contra un STS y un IAM Credentials falsos en 127.0.0.1.

Uso: python3 -m unittest discover -s fase3/infra/registro/pruebas
Necesita sh y curl; no sale a internet ni usa credenciales reales.
"""

import http.server
import json
import os
import pathlib
import subprocess
import tempfile
import threading
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parent.parent / "token-registro.sh"
TOKEN_K8S = "eyJhbGciOiJSUzI1NiJ9.token-de-kubernetes.firma"
FEDERADO = "token-federado-123"
ACCESO = "token-de-acceso-456"
AUDIENCIA = "//iam.googleapis.com/projects/123/locations/global/workloadIdentityPools/t23-cluster/providers/kubernetes"
CUENTA = "t23-jenkins@proyecto-de-prueba.iam.gserviceaccount.com"


class ServidorFalso(http.server.ThreadingHTTPServer):
    def __init__(self):
        super().__init__(("127.0.0.1", 0), Manejador)
        self.pedidos = []
        self.estado_sts = 200


class Manejador(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        largo = int(self.headers.get("Content-Length", 0))
        cuerpo = self.rfile.read(largo).decode()
        self.server.pedidos.append({"ruta": self.path, "cabeceras": dict(self.headers), "cuerpo": cuerpo})
        if self.path == "/sts/v1/token":
            if self.server.estado_sts != 200:
                self.responder(self.server.estado_sts, '{"error":"invalid_grant"}')
            else:
                # Compacto, como responde STS
                self.responder(200, json.dumps({"access_token": FEDERADO, "token_type": "Bearer", "expires_in": 3599}))
        elif self.path == f"/iam/v1/projects/-/serviceAccounts/{CUENTA}:generateAccessToken":
            # Con saltos de línea, como responde IAM Credentials
            self.responder(200, json.dumps({"accessToken": ACCESO, "expireTime": "2026-12-26T12:00:00Z"}, indent=2))
        else:
            self.responder(404, "{}")

    def responder(self, codigo, texto):
        datos = texto.encode()
        self.send_response(codigo)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(datos)))
        self.end_headers()
        self.wfile.write(datos)

    def log_message(self, *args):
        pass


class TokenRegistro(unittest.TestCase):
    def setUp(self):
        self.servidor = ServidorFalso()
        threading.Thread(target=self.servidor.serve_forever, daemon=True).start()
        base = f"http://127.0.0.1:{self.servidor.server_address[1]}"
        self.dir = tempfile.TemporaryDirectory()
        self.archivo_token = pathlib.Path(self.dir.name) / "token"
        self.archivo_token.write_text(TOKEN_K8S)
        self.entorno = {
            "PATH": os.environ["PATH"],
            "AUDIENCIA": AUDIENCIA,
            "CUENTA_SERVICIO": CUENTA,
            "TOKEN_K8S": str(self.archivo_token),
            "URL_STS": f"{base}/sts/v1/token",
            "URL_IAM": f"{base}/iam/v1",
        }

    def tearDown(self):
        self.servidor.shutdown()
        self.servidor.server_close()
        self.dir.cleanup()

    def correr(self, **cambios):
        entorno = {**self.entorno, **cambios}
        entorno = {k: v for k, v in entorno.items() if v is not None}
        return subprocess.run(["sh", str(SCRIPT)], env=entorno, capture_output=True, text=True, timeout=30)

    def test_imprime_solo_el_token_de_la_cuenta_de_jenkins(self):
        r = self.correr()
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(r.stdout, ACCESO + "\n")

    def test_cambia_el_token_de_kubernetes_en_sts(self):
        self.correr()
        sts = json.loads(self.servidor.pedidos[0]["cuerpo"])
        self.assertEqual(sts["subjectToken"], TOKEN_K8S)
        self.assertEqual(sts["audience"], AUDIENCIA)
        self.assertEqual(sts["grantType"], "urn:ietf:params:oauth:grant-type:token-exchange")
        self.assertEqual(sts["subjectTokenType"], "urn:ietf:params:oauth:token-type:jwt")
        self.assertEqual(sts["requestedTokenType"], "urn:ietf:params:oauth:token-type:access_token")

    def test_pide_un_token_corto_con_el_federado(self):
        self.correr()
        iam = self.servidor.pedidos[1]
        self.assertEqual(iam["cabeceras"]["Authorization"], f"Bearer {FEDERADO}")
        cuerpo = json.loads(iam["cuerpo"])
        self.assertEqual(cuerpo["lifetime"], "1800s")
        self.assertEqual(cuerpo["scope"], ["https://www.googleapis.com/auth/cloud-platform"])

    def test_falla_sin_audiencia(self):
        r = self.correr(AUDIENCIA=None)
        self.assertNotEqual(r.returncode, 0)
        self.assertEqual(r.stdout, "")
        self.assertIn("AUDIENCIA", r.stderr)

    def test_falla_sin_el_token_proyectado(self):
        r = self.correr(TOKEN_K8S=str(pathlib.Path(self.dir.name) / "no-existe"))
        self.assertNotEqual(r.returncode, 0)
        self.assertEqual(r.stdout, "")
        self.assertEqual(self.servidor.pedidos, [])

    def test_si_sts_rechaza_falla_sin_mostrar_tokens(self):
        self.servidor.estado_sts = 403
        r = self.correr()
        self.assertNotEqual(r.returncode, 0)
        self.assertEqual(r.stdout, "")
        self.assertNotIn(TOKEN_K8S, r.stderr)
        self.assertEqual(len(self.servidor.pedidos), 1, "no llega a pedir el token de la cuenta")


if __name__ == "__main__":
    unittest.main()
