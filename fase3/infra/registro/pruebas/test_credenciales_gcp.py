"""Pruebas del plugin de credenciales del kubelet (T12) contra un servidor de metadatos falso en 127.0.0.1.

Uso: python3 -m unittest discover -s fase3/infra/registro/pruebas
"""

import http.server
import json
import os
import pathlib
import subprocess
import sys
import threading
import unittest

PLUGIN = pathlib.Path(__file__).resolve().parent.parent / "credenciales-gcp"
RUTA_TOKEN = "/computeMetadata/v1/instance/service-accounts/default/token"
IMAGEN = "us-central1-docker.pkg.dev/proyecto-de-prueba/t23-imagenes/monolito:0123456789ab"


class MetadatosFalsos(http.server.ThreadingHTTPServer):
    def __init__(self):
        super().__init__(("127.0.0.1", 0), Manejador)
        self.pedidos = []
        self.estado = 200
        self.expira_en = 3599


class Manejador(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.server.pedidos.append({"ruta": self.path, "cabeceras": dict(self.headers)})
        if self.server.estado != 200 or self.path != RUTA_TOKEN:
            codigo = self.server.estado if self.server.estado != 200 else 404
            self.send_response(codigo)
            self.end_headers()
            return
        datos = json.dumps(
            {"access_token": "token-del-nodo", "expires_in": self.server.expira_en, "token_type": "Bearer"}
        ).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(datos)))
        self.end_headers()
        self.wfile.write(datos)

    def log_message(self, *args):
        pass


class CredencialesGcp(unittest.TestCase):
    def setUp(self):
        self.metadatos = MetadatosFalsos()
        threading.Thread(target=self.metadatos.serve_forever, daemon=True).start()

    def tearDown(self):
        self.metadatos.shutdown()
        self.metadatos.server_close()

    def correr(self, pedido=None):
        if pedido is None:
            pedido = {
                "apiVersion": "credentialprovider.kubelet.k8s.io/v1",
                "kind": "CredentialProviderRequest",
                "image": IMAGEN,
            }
        entorno = {
            "PATH": os.environ["PATH"],
            "CREDENCIALES_GCP_METADATA": f"http://127.0.0.1:{self.metadatos.server_address[1]}",
        }
        return subprocess.run(
            [sys.executable, "-I", str(PLUGIN)], input=json.dumps(pedido),
            env=entorno, capture_output=True, text=True, timeout=30,
        )

    def respuesta(self):
        r = self.correr()
        self.assertEqual(r.returncode, 0, r.stderr)
        return json.loads(r.stdout)

    def test_responde_en_el_formato_del_kubelet(self):
        res = self.respuesta()
        self.assertEqual(res["apiVersion"], "credentialprovider.kubelet.k8s.io/v1")
        self.assertEqual(res["kind"], "CredentialProviderResponse")
        self.assertEqual(res["cacheKeyType"], "Registry")

    def test_usuario_oauth2_y_token_del_nodo_para_el_servidor_de_la_imagen(self):
        res = self.respuesta()
        self.assertEqual(
            res["auth"],
            {"us-central1-docker.pkg.dev": {"username": "oauth2accesstoken", "password": "token-del-nodo"}},
        )

    def test_pide_el_token_de_la_cuenta_del_nodo_al_servidor_de_metadatos(self):
        self.respuesta()
        pedido = self.metadatos.pedidos[0]
        self.assertEqual(pedido["ruta"], RUTA_TOKEN)
        self.assertEqual(pedido["cabeceras"]["Metadata-Flavor"], "Google")

    def test_el_kubelet_guarda_el_token_menos_tiempo_del_que_dura(self):
        self.assertEqual(self.respuesta()["cacheDuration"], "3299s")

    def test_token_por_vencer_no_se_guarda(self):
        self.metadatos.expira_en = 200
        self.assertEqual(self.respuesta()["cacheDuration"], "0s")

    def test_sin_metadatos_falla_sin_respuesta(self):
        self.metadatos.estado = 500
        r = self.correr()
        self.assertNotEqual(r.returncode, 0)
        self.assertEqual(r.stdout, "")

    def test_rechaza_lo_que_no_es_un_pedido_del_kubelet(self):
        r = self.correr({"kind": "Otra", "image": IMAGEN})
        self.assertNotEqual(r.returncode, 0)
        self.assertEqual(r.stdout, "")
        self.assertEqual(self.metadatos.pedidos, [])


if __name__ == "__main__":
    unittest.main()
