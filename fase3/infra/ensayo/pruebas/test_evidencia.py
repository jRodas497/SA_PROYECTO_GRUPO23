"""Pruebas de evidencia.sh (T15) con kubectl, terraform, curl y openssl falsos: no usan clúster ni GCP.

Uso: python3 -m unittest discover -s fase3/infra/ensayo/pruebas
Necesita bash y python3.
"""

import json
import os
import pathlib
import re
import subprocess
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parent.parent / "evidencia.sh"
AUDITORIA = SCRIPT.parents[3] / "fase2/servicios/inventario/auditoria/auditoria_sobreventa.sql"

PROYECTO = "proyecto-prueba-123"
IP_BORDE = "203.0.113.30"

# Salida de kubectl con todo lo que no debe quedar en la evidencia, y lo que sí
SALIDA_KUBECTL = f"""NAME     STATUS     ROLES           INTERNAL-IP   EXTERNAL-IP
t23-cp   Ready      control-plane   10.10.0.10    198.51.100.7
t23-w1   Ready      <none>          10.10.0.11    <none>
t23-w2   NotReady   <none>          10.10.0.12    <none>
Pulling image "us-central1-docker.pkg.dev/{PROYECTO}/t23-imagenes/pagos:1"
serviceAccount t23-jenkins@{PROYECTO}.iam.gserviceaccount.com
dueño alguien@example.com
Authorization: Bearer eyJhbGciOi.cuerpo.firma
ingress ticketera.203-0-113-30.sslip.io {IP_BORDE}
"""

# Programas falsos: registran cada llamada y responden según el entorno
FALSO = r"""#!/usr/bin/env python3
import json, os, pathlib, sys
prog = pathlib.Path(sys.argv[0]).name
args = sys.argv[1:]
with open(os.environ["FALSO_REGISTRO"], "a") as f:
    f.write(json.dumps({"prog": prog, "args": args}) + "\n")
if prog == "kubectl":
    if os.environ.get("FALSO_API_CAIDA"):
        print("The connection to the server 10.10.0.10:6443 was refused", file=sys.stderr)
        sys.exit(1)
    if "-i" in args:
        with open(os.environ["FALSO_REGISTRO"], "a") as f:
            f.write(json.dumps({"prog": "kubectl-entrada", "args": [sys.stdin.read()]}) + "\n")
    if args[:3] == ["get", "nodes", "--no-headers"]:
        print("t23-cp Ready\nt23-w1 Ready\nt23-w2 NotReady")
    elif any(a.startswith("jsonpath={range") for a in args):
        # nombre y nodo de cada pod del selector; t23-w2 es el nodo caído
        print({"cnpg.io/cluster=postgres,cnpg.io/instanceRole=primary": "postgres-2 t23-w1",
               "strimzi.io/cluster=ticketera,strimzi.io/broker-role=true": "ticketera-doble-2 t23-w2\nticketera-doble-1 t23-w1",
               "app.kubernetes.io/name=redis": "redis-0 " + os.environ.get("FALSO_NODO_REDIS", "t23-w1"),
               "app.kubernetes.io/name=mlflow": "mlflow-7d9f-abcde t23-cp"}[args[args.index("-l") + 1]])
    else:
        print(open(os.environ["FALSO_SALIDA"]).read())
elif prog == "terraform":
    print(open(os.environ["FALSO_SALIDA"]).read())
    sys.exit(int(os.environ.get("FALSO_RC_PLAN", "0")))
elif prog == "curl":
    if "@-" in args:
        entrada = sys.stdin.buffer.read()
        with open(os.environ["FALSO_REGISTRO"], "a") as f:
            f.write(json.dumps({"prog": "curl-entrada", "args": [entrada.hex()]}) + "\n")
    codigos = pathlib.Path(os.environ["FALSO_CODIGOS"])
    lineas = [l for l in codigos.read_text().splitlines() if l.strip()]
    linea, resto = (lineas[0], lineas[1:]) if lineas else ("000", [])
    codigos.write_text("\n".join(resto))
    codigo, *extra = linea.split()
    opciones = dict(e.split("=", 1) for e in extra)
    if "-D" in args and codigo != "000":
        cab = f"HTTP/1.1 {codigo} OK\r\ncontent-type: application/grpc-web+proto\r\n"
        if "h" in opciones:
            cab += f"grpc-status: {opciones['h']}\r\n"
        pathlib.Path(args[args.index("-D") + 1]).write_text(cab + "\r\n")
    salida = args[args.index("-o") + 1] if "-o" in args else "/dev/null"
    if salida != "/dev/null" and codigo != "000":
        cuerpo = b"\x00\x00\x00\x00\x00"
        if "c" in opciones:
            trailer = f"grpc-status:{opciones['c']}\r\ngrpc-message:\r\n".encode()
            cuerpo += b"\x80" + len(trailer).to_bytes(4, "big") + trailer
        pathlib.Path(salida).write_bytes(cuerpo)
    sys.stdout.write(f"{codigo} 0.123")
    sys.exit(0 if codigo != "000" else 28)
elif prog == "gcloud":
    if "instances" in args:
        print("NAME    ZONE           STATUS\nt23-cp  us-central1-a  RUNNING\nt23-w2  us-central1-a  TERMINATED")
    else:
        print("NAME               ORIGEN              PERMITE\n"
              "t23-admin          190.104.1.2/32      tcp:22,tcp:6443\n"
              "t23-web            0.0.0.0/0           tcp:80,tcp:443\n"
              "t23-ensayo-manual  192.0.2.1/32        tcp:30090")
elif prog == "openssl":
    if args[:1] == ["s_client"]:
        print("-----BEGIN CERTIFICATE-----\nfalso\n-----END CERTIFICATE-----")
    else:
        sys.stdin.read()
        print("subject=CN=auth.203-0-113-30.sslip.io\nissuer=C=US, O=Let's Encrypt, CN=E7\nserial=0A1B")
"""

# Verbos que el script puede usar: solo lectura
LECTURA = {"kubectl": {"get", "describe"}, "terraform": {"plan"}, "gcloud": {"list"}}


def verbo(prog, args):
    """Verbo de la llamada: kubectl -n borde get ... -> get; terraform -chdir=x plan -> plan;
    gcloud compute instances list ... -> list."""
    posicionales, i = [], 0
    while i < len(args):
        if args[i] in ("-n", "--namespace", "--project", "--zone"):
            i += 2
        elif args[i].startswith("-"):
            i += 1
        else:
            posicionales.append(args[i])
            i += 1
    return posicionales[2] if prog == "gcloud" else posicionales[0]


class Evidencia(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        base = pathlib.Path(self.tmp.name)
        bin_dir = base / "bin"
        bin_dir.mkdir()
        for prog in ("kubectl", "terraform", "curl", "openssl", "gcloud"):
            p = bin_dir / prog
            p.write_text(FALSO)
            p.chmod(0o755)
        self.registro = base / "registro.jsonl"
        self.registro.write_text("")
        self.salida = base / "salida.txt"
        self.salida.write_text(SALIDA_KUBECTL)
        self.codigos = base / "codigos.txt"
        self.evidencias = base / "evidencias"
        self.entorno = {
            "PATH": f"{bin_dir}:{os.environ['PATH']}",
            "FALSO_REGISTRO": str(self.registro),
            "FALSO_SALIDA": str(self.salida),
            "FALSO_CODIGOS": str(self.codigos),
            "EVIDENCIAS": str(self.evidencias),
            "TF_DIR": str(base / "produccion"),
            "FECHA": "20261228",
            "PROYECTO": PROYECTO,
            "IP_BORDE": IP_BORDE,
            "SONDA_INTERVALO": "0",
            "LC_ALL": "C.UTF-8",
        }

    def tearDown(self):
        self.tmp.cleanup()

    def correr(self, *args, **extra):
        entorno = dict(self.entorno, **extra)
        entorno = {k: v for k, v in entorno.items() if v is not None}
        return subprocess.run(["bash", str(SCRIPT), *args], env=entorno, capture_output=True, text=True, timeout=30)

    def carpeta(self, escenario):
        return self.evidencias / f"20261228-{escenario}"

    def llamadas(self):
        return [json.loads(l) for l in self.registro.read_text().splitlines() if l]

    def dentro_de_los_pods(self):
        """Lo que el script corre con kubectl exec: lo que va después de '--'."""
        return [c["args"][c["args"].index("--") + 1:] for c in self.llamadas()
                if c["prog"] == "kubectl" and "exec" in c["args"]]

    # abrir y marcar

    def test_abrir_crea_la_carpeta_y_anota_el_inicio(self):
        r = self.correr("abrir", "vm-caida")
        self.assertEqual(r.returncode, 0, r.stderr)
        filas = (self.carpeta("vm-caida") / "tiempos.tsv").read_text().splitlines()
        self.assertEqual(filas[0], "hora_utc\tevento\tnota")
        self.assertRegex(filas[1], r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ\tinicio\t")

    def test_abrir_no_pisa_un_escenario_que_ya_existe(self):
        self.correr("abrir", "vm-caida")
        r = self.correr("abrir", "vm-caida", FECHA="20261229")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("ya existe", r.stderr)
        self.assertFalse((self.evidencias / "20261229-vm-caida").exists())

    def test_nombre_con_barra_o_mayusculas_se_rechaza(self):
        for nombre in ("../fuera", "VM", "a b", ""):
            r = self.correr("abrir", nombre)
            self.assertEqual(r.returncode, 2, nombre)
        self.assertFalse(self.evidencias.exists())

    def test_marcar_sin_abrir_falla(self):
        r = self.correr("marcar", "vm-caida", "falla")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("abrir", r.stderr)

    def test_marcar_anota_la_hora_utc_el_evento_y_la_nota_en_una_linea(self):
        self.correr("abrir", "vm-caida")
        r = self.correr("marcar", "vm-caida", "falla", "t23-w2 detenida\tdesde la consola\n")
        self.assertEqual(r.returncode, 0, r.stderr)
        ultima = (self.carpeta("vm-caida") / "tiempos.tsv").read_text().splitlines()[-1]
        self.assertRegex(ultima, r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ\tfalla\tt23-w2 detenida desde la consola\s*$")

    # foto, certificado y plan: lo que se guarda no lleva datos sensibles y solo se usan comandos de lectura

    def test_foto_tapa_proyecto_correos_tokens_e_ip_publicas(self):
        self.correr("abrir", "vm-caida")
        r = self.correr("foto", "vm-caida", "antes")
        self.assertEqual(r.returncode, 0, r.stderr)
        texto = (self.carpeta("vm-caida") / "antes.txt").read_text()
        for no_debe in (PROYECTO, "198.51.100.7", "alguien@example.com", "eyJhbGciOi", "t23-jenkins@"):
            self.assertNotIn(no_debe, texto)
        for debe in ("<proyecto>", "<ip-publica>", "<correo>", "Bearer <token>", "10.10.0.12", IP_BORDE,
                     "ticketera.203-0-113-30.sslip.io"):
            self.assertIn(debe, texto)

    def test_foto_describe_solo_los_nodos_que_no_estan_listos(self):
        self.correr("abrir", "vm-caida")
        self.correr("foto", "vm-caida", "durante")
        describe = [c["args"] for c in self.llamadas() if c["args"][:2] == ["describe", "node"]]
        self.assertEqual(describe, [["describe", "node", "t23-w2"]])

    def test_foto_sigue_aunque_el_api_no_responda(self):
        self.correr("abrir", "control-apagado")
        r = self.correr("foto", "control-apagado", "durante", FALSO_API_CAIDA="1")
        self.assertEqual(r.returncode, 0, r.stderr)
        texto = (self.carpeta("control-apagado") / "durante.txt").read_text()
        self.assertIn("falló con código 1", texto)
        self.assertIn("$ kubectl get events", texto)

    def test_foto_y_datos_sin_proyecto_no_guardan_nada(self):
        self.correr("abrir", "vm-caida")
        for accion in ("foto", "datos"):
            r = self.correr(accion, "vm-caida", "antes", PROYECTO=None)
            self.assertNotEqual(r.returncode, 0, accion)
            self.assertIn("Falta PROYECTO", r.stderr)
        self.assertTrue(self.carpeta("vm-caida").is_dir())
        self.assertFalse((self.carpeta("vm-caida") / "antes.txt").exists())

    def test_foto_no_pisa_otra_con_la_misma_etiqueta(self):
        self.correr("abrir", "vm-caida")
        self.correr("foto", "vm-caida", "antes")
        r = self.correr("foto", "vm-caida", "antes")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("ya existe", r.stderr)

    def test_certificado_guarda_emisor_y_estado_en_cert_manager(self):
        self.correr("abrir", "tls")
        r = self.correr("certificado", "tls", "recuperado", "ticketera.203-0-113-30.sslip.io")
        self.assertEqual(r.returncode, 0, r.stderr)
        texto = (self.carpeta("tls") / "recuperado.txt").read_text()
        self.assertIn("issuer=C=US, O=Let's Encrypt", texto)
        self.assertIn("$ kubectl -n borde get certificate", texto)
        s_client = [c["args"] for c in self.llamadas() if c["prog"] == "openssl" and c["args"][:1] == ["s_client"]]
        self.assertIn("ticketera.203-0-113-30.sslip.io:443", s_client[0])

    def test_plan_con_diferencias_lo_dice_y_tapa_el_proyecto(self):
        self.salida.write_text(f'  ~ desired_status = "TERMINATED" -> "RUNNING"\n  id = "projects/{PROYECTO}/zones/us-central1-a/instances/t23-w2"\n')
        self.correr("abrir", "vm-caida")
        r = self.correr("plan", "vm-caida", "drift", FALSO_RC_PLAN="2")
        self.assertEqual(r.returncode, 0, r.stderr)
        texto = (self.carpeta("vm-caida") / "drift.txt").read_text()
        self.assertIn("Resultado: hay diferencias", texto)
        self.assertIn('"TERMINATED" -> "RUNNING"', texto)
        self.assertNotIn(PROYECTO, texto)

    def test_plan_sin_cambios_lo_dice(self):
        self.salida.write_text("No changes. Your infrastructure matches the configuration.\n")
        self.correr("abrir", "vm-caida")
        self.correr("plan", "vm-caida", "despues", FALSO_RC_PLAN="0")
        self.assertIn("Resultado: sin cambios", (self.carpeta("vm-caida") / "despues.txt").read_text())

    def test_plan_que_falla_devuelve_error_y_guarda_la_salida(self):
        self.salida.write_text("Error: Error acquiring the state lock\n")
        self.correr("abrir", "vm-caida")
        r = self.correr("plan", "vm-caida", "drift", FALSO_RC_PLAN="1")
        self.assertEqual(r.returncode, 1)
        self.assertIn("Resultado: terraform plan falló", (self.carpeta("vm-caida") / "drift.txt").read_text())

    def test_solo_usa_comandos_de_lectura(self):
        self.correr("abrir", "todo")
        self.correr("foto", "todo", "a")
        self.correr("certificado", "todo", "b", "ticketera.203-0-113-30.sslip.io")
        self.correr("plan", "todo", "c")
        self.correr("gcp", "todo", "d")
        usados = {(c["prog"], verbo(c["prog"], c["args"])) for c in self.llamadas() if c["prog"] in LECTURA}
        for prog, v in usados:
            self.assertIn(v, LECTURA[prog], (prog, v))
        self.assertEqual({p for p, _ in usados}, {"kubectl", "terraform", "gcloud"})

    def test_gcp_guarda_vms_y_reglas_sin_las_ip_del_equipo_ni_el_proyecto(self):
        self.correr("abrir", "vm-caida")
        r = self.correr("gcp", "vm-caida", "durante")
        self.assertEqual(r.returncode, 0, r.stderr)
        texto = (self.carpeta("vm-caida") / "durante.txt").read_text()
        for debe in ("t23-w2  us-central1-a  TERMINATED", "t23-ensayo-manual", "0.0.0.0/0", "<ip-publica>/32"):
            self.assertIn(debe, texto)
        for no_debe in ("190.104.1.2", PROYECTO):
            self.assertNotIn(no_debe, texto)
        filtros = [a for c in self.llamadas() if c["prog"] == "gcloud" for a in c["args"] if a.startswith("--filter")]
        self.assertTrue(any("t23-red" in f for f in filtros), filtros)

    # datos: lo que debe sobrevivir a la falla, leído dentro de los pods

    def test_datos_guarda_postgres_redis_kafka_y_mlflow_sin_datos_sensibles(self):
        self.correr("abrir", "vm-caida")
        r = self.correr("datos", "vm-caida", "antes")
        self.assertEqual(r.returncode, 0, r.stderr)
        texto = (self.carpeta("vm-caida") / "antes.txt").read_text()
        for debe in ("FROM inventario.reservas", "FROM ordenes.ordenes", "pg_stat_replication", "auditoria_sobreventa.sql",
                     "redis-cli DBSIZE", "redis-cli INFO persistence", "get kafkatopic", "--under-replicated-partitions",
                     "kafka-consumer-groups.sh", "exec -i mlflow-7d9f-abcde"):
            self.assertIn(debe, texto)
        for no_debe in (PROYECTO, "198.51.100.7", "alguien@example.com", "eyJhbGciOi"):
            self.assertNotIn(no_debe, texto)

    def test_datos_consulta_el_primario_de_postgres_en_solo_lectura(self):
        self.correr("abrir", "vm-caida")
        self.correr("datos", "vm-caida", "antes")
        psql = [c for c in self.dentro_de_los_pods() if c[0] == "psql"]
        self.assertEqual(len(psql), 4, psql)  # reservas, órdenes, auditoría y replicación
        for c in psql:
            self.assertTrue(any("default_transaction_read_only=on" in a for a in c), c)
        pods = {c["args"][c["args"].index("--") - 3] for c in self.llamadas()
                if c["prog"] == "kubectl" and "exec" in c["args"] and "psql" in c["args"]}
        self.assertEqual(pods, {"postgres-2"})
        entradas = [c["args"][0] for c in self.llamadas() if c["prog"] == "kubectl-entrada"]
        self.assertIn(AUDITORIA.read_text(), entradas)

    def test_datos_dentro_de_los_pods_solo_lee(self):
        self.correr("abrir", "vm-caida")
        self.correr("datos", "vm-caida", "antes")
        programas = set()
        for c in self.dentro_de_los_pods():
            poca_memoria = c[:2] == ["env", "KAFKA_HEAP_OPTS=-Xmx64m"]
            if poca_memoria:
                c = c[2:]
            p = pathlib.Path(c[0]).name
            programas.add(p)
            if p == "redis-cli":
                self.assertIn(c[1:], (["DBSIZE"], ["INFO", "persistence"]))
            elif p.startswith("kafka-"):
                # La herramienta corre junto al broker, que tiene límite de memoria
                self.assertTrue(poca_memoria, c)
                self.assertIn("--describe", c)
                self.assertFalse({"--delete", "--alter", "--create", "--reset-offsets", "--execute"} & set(c), c)
        self.assertEqual(programas, {"psql", "redis-cli", "kafka-topics.sh", "kafka-consumer-groups.sh", "python"})
        mlflow = [c["args"][0] for c in self.llamadas() if c["prog"] == "kubectl-entrada" and "urlopen" in c["args"][0]]
        self.assertEqual(len(mlflow), 1)
        for no_debe in ("data=", "method", "Request("):
            self.assertNotIn(no_debe, mlflow[0])
        verbos = {verbo("kubectl", c["args"]) for c in self.llamadas() if c["prog"] == "kubectl"}
        self.assertEqual(verbos, {"get", "exec"})

    def test_datos_sin_api_lo_anota_y_sigue(self):
        self.correr("abrir", "control-apagado")
        r = self.correr("datos", "control-apagado", "durante", FALSO_API_CAIDA="1")
        self.assertEqual(r.returncode, 0, r.stderr)
        texto = (self.carpeta("control-apagado") / "durante.txt").read_text()
        for falta in ("sin primario de PostgreSQL", "sin Redis", "sin broker de Kafka", "sin MLflow"):
            self.assertIn(falta, texto)
        self.assertIn("falló con código 1", texto)  # kubectl get kafkatopic
        self.assertEqual(self.dentro_de_los_pods(), [])

    def test_datos_no_entra_a_pods_de_un_nodo_caido(self):
        # Con la VM apagada sus pods siguen "Running" unos minutos, y un exec a ellos espera hasta vencerse
        self.correr("abrir", "vm-caida")
        r = self.correr("datos", "vm-caida", "durante", FALSO_NODO_REDIS="t23-w2")
        self.assertEqual(r.returncode, 0, r.stderr)
        pods = {c["args"][c["args"].index("--") - 3] for c in self.llamadas()
                if c["prog"] == "kubectl" and "exec" in c["args"]}
        self.assertEqual(pods, {"postgres-2", "ticketera-doble-1", "mlflow-7d9f-abcde"})
        self.assertIn("sin Redis", (self.carpeta("vm-caida") / "durante.txt").read_text())

    # sonda y resumen

    def test_sonda_anota_codigo_y_tiempo_de_cada_pedido(self):
        self.codigos.write_text("200\n502\n000\n200\n")
        self.correr("abrir", "vm-caida")
        r = self.correr("sonda", "vm-caida", "https://ticketera.203-0-113-30.sslip.io/", "4")
        self.assertEqual(r.returncode, 0, r.stderr)
        filas = (self.carpeta("vm-caida") / "sonda.tsv").read_text().splitlines()
        self.assertEqual(filas[0], "hora_utc\turl\tcodigo\tsegundos\tgrpc")
        self.assertEqual([f.split("\t")[2] for f in filas[1:]], ["200", "502", "000", "200"])
        self.assertTrue(all(f.split("\t")[3:] == ["0.123", "-"] for f in filas[1:]))
        self.assertFalse(any(c["prog"] == "curl-entrada" for c in self.llamadas()))

    def test_sonda_grpc_web_hace_la_llamada_del_navegador_y_anota_el_estado(self):
        self.codigos.write_text("200 h=16\n200 h=14\n200 c=0\n000\n404\n")
        self.correr("abrir", "pod-fachada")
        url = "https://ticketera.203-0-113-30.sslip.io/ticketera.v1.CatalogoService/ListarEventos"
        r = self.correr("sonda", "pod-fachada", url, "5")
        self.assertEqual(r.returncode, 0, r.stderr)
        filas = (self.carpeta("pod-fachada") / "sonda.tsv").read_text().splitlines()[1:]
        self.assertEqual([(f.split("\t")[2], f.split("\t")[4]) for f in filas],
                         [("200", "16"), ("200", "14"), ("200", "0"), ("000", "-"), ("404", "-")])
        curl = [c["args"] for c in self.llamadas() if c["prog"] == "curl"]
        self.assertTrue(all("content-type: application/grpc-web+proto" in a for a in curl))
        self.assertFalse(any(a.lower().startswith("authorization") for args in curl for a in args))
        entradas = [c["args"][0] for c in self.llamadas() if c["prog"] == "curl-entrada"]
        self.assertEqual(entradas, ["0000000000"] * 5)

    def test_sonda_rechaza_lo_que_no_es_una_url(self):
        self.correr("abrir", "vm-caida")
        r = self.correr("sonda", "vm-caida", "ticketera; rm -rf /", "1")
        self.assertEqual(r.returncode, 2)

    def test_resumen_calcula_tiempos_desde_la_falla_y_la_racha_de_fallas(self):
        self.correr("abrir", "vm-caida")
        c = self.carpeta("vm-caida")
        (c / "tiempos.tsv").write_text(
            "hora_utc\tevento\tnota\n"
            "2026-12-28T22:00:00Z\tinicio\t\n"
            "2026-12-28T22:01:00Z\tfalla\tt23-w2 detenida\n"
            "2026-12-28T22:01:52Z\tdeteccion\tnodo NotReady\n"
            "2026-12-28T22:03:10Z\tdiagnostico\t\n"
            "2026-12-28T22:06:00Z\trecuperacion\tapply\n")
        url = "https://ticketera.203-0-113-30.sslip.io/"
        codigos = ["200", "200", "000", "502", "000", "200", "000", "200"]
        (c / "sonda.tsv").write_text("hora_utc\turl\tcodigo\tsegundos\tgrpc\n" + "".join(
            f"2026-12-28T22:01:{10 + i:02d}Z\t{url}\t{cod}\t0.1\t-\n" for i, cod in enumerate(codigos)))
        r = self.correr("resumen", "vm-caida")
        self.assertEqual(r.returncode, 0, r.stderr)
        texto = (c / "resumen.md").read_text()
        self.assertRegex(texto, r"\| deteccion \| 2026-12-28T22:01:52Z \| 52 s \|")
        self.assertRegex(texto, r"\| recuperacion \| 2026-12-28T22:06:00Z \| 300 s \|")
        self.assertRegex(texto, re.escape(f"| {url} | 8 | 4 |") + r" 3 seguidos, de 2026-12-28T22:01:12Z a 2026-12-28T22:01:14Z \|")
        self.assertEqual(texto, r.stdout)

    def test_resumen_cuenta_una_redireccion_como_falla(self):
        self.correr("abrir", "tls")
        c = self.carpeta("tls")
        url = "https://ticketera.203-0-113-30.sslip.io/"
        (c / "sonda.tsv").write_text("hora_utc\turl\tcodigo\tsegundos\tgrpc\n"
                                     f"2026-12-28T22:01:10Z\t{url}\t200\t0.1\t-\n"
                                     f"2026-12-28T22:01:11Z\t{url}\t301\t0.1\t-\n")
        r = self.correr("resumen", "tls")
        self.assertIn(f"| {url} | 2 | 1 | 1 seguidos, de 2026-12-28T22:01:11Z a 2026-12-28T22:01:11Z |", r.stdout)

    def test_resumen_en_grpc_web_cuenta_como_respuesta_solo_lo_que_contesta_el_servicio(self):
        self.correr("abrir", "pod-fachada")
        c = self.carpeta("pod-fachada")
        url = "https://ticketera.203-0-113-30.sslip.io/ticketera.v1.CatalogoService/ListarEventos"
        filas = [("200", "16"), ("200", "0"), ("200", "7"), ("200", "14"), ("200", "-"), ("000", "-"), ("200", "16")]
        (c / "sonda.tsv").write_text("hora_utc\turl\tcodigo\tsegundos\tgrpc\n" + "".join(
            f"2026-12-28T22:01:{10 + i:02d}Z\t{url}\t{h}\t0.1\t{g}\n" for i, (h, g) in enumerate(filas)))
        r = self.correr("resumen", "pod-fachada")
        self.assertIn(f"| {url} | 7 | 3 | 3 seguidos, de 2026-12-28T22:01:13Z a 2026-12-28T22:01:15Z |", r.stdout)

    def test_resumen_sin_falla_ni_sonda_no_inventa_tiempos(self):
        self.correr("abrir", "vm-caida")
        r = self.correr("resumen", "vm-caida")
        self.assertEqual(r.returncode, 0, r.stderr)
        texto = (self.carpeta("vm-caida") / "resumen.md").read_text()
        self.assertIn("| inicio |", texto)
        self.assertIn("Sin evento falla", texto)
        self.assertIn("Sin sonda", texto)


if __name__ == "__main__":
    unittest.main()
