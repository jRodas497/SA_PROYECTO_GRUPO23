"""Pruebas sin clúster de las dependencias (T13): renderizan cada carpeta con kubectl kustomize y revisan lo que
la Fase 3 cambia de los manifiestos de la Fase 2 (fase2/infra).

Uso: python3 -m unittest discover -s fase3/infra/dependencias/pruebas
Necesita kubectl (trae kustomize) y PyYAML.
"""

import hashlib
import pathlib
import re
import subprocess
import unittest

import yaml

DIR = pathlib.Path(__file__).resolve().parent.parent
FASE2 = DIR.parent.parent.parent / "fase2"
CAPAS = ("namespaces", "complementos", "datos", "kafka", "esquemas", "keycloak", "mlflow", "monitoreo")

_renders = {}


def render(capa):
    """Documentos de una carpeta, como los aplica el rol dependencias."""
    if capa not in _renders:
        salida = subprocess.run(
            ["kubectl", "kustomize", "--load-restrictor", "LoadRestrictionsNone", str(DIR / capa)],
            check=True, capture_output=True, text=True,
        ).stdout
        _renders[capa] = [d for d in yaml.safe_load_all(salida) if d]
    return _renders[capa]


def uno(capa, kind, nombre):
    encontrados = [d for d in render(capa) if d["kind"] == kind and d["metadata"]["name"] == nombre]
    if len(encontrados) != 1:
        raise AssertionError(f"{capa}: se esperaba un {kind}/{nombre} y hay {len(encontrados)}")
    return encontrados[0]


def plantilla(doc):
    """Spec del pod de un Deployment, StatefulSet o Job."""
    return doc["spec"]["template"]["spec"]


def entorno(contenedor):
    return {e["name"]: e for e in contenedor.get("env", [])}


def mib(cantidad):
    """Memoria de Kubernetes (Mi o Gi) en MiB."""
    numero, unidad = re.fullmatch(r"(\d+)(Mi|Gi)", cantidad).groups()
    return int(numero) * (1024 if unidad == "Gi" else 1)


class Namespaces(unittest.TestCase):

    def test_niveles_de_pod_security(self):
        niveles = {d["metadata"]["name"]: d["metadata"]["labels"]["pod-security.kubernetes.io/enforce"]
                   for d in render("namespaces")}
        self.assertEqual(niveles, {"aplicacion": "restricted", "datos": "restricted", "plataforma": "baseline",
                                   "observabilidad": "privileged", "cnpg-system": "restricted"})

    def test_cada_uno_con_su_capa(self):
        for d in render("namespaces"):
            self.assertIn("ticketera.io/capa", d["metadata"]["labels"])


class Complementos(unittest.TestCase):
    """local-path y metrics-server: copias de las publicaciones oficiales con los parches de la Fase 3."""

    def test_copias_sin_cambios(self):
        texto = (DIR / "complementos/kustomization.yaml").read_text()
        for archivo, suma in re.findall(r"#\s+(\S+\.yaml)\s.*\n#\s+sha256 ([0-9a-f]{64})", texto):
            with self.subTest(archivo):
                self.assertEqual(hashlib.sha256((DIR / "complementos" / archivo).read_bytes()).hexdigest(), suma)
        self.assertEqual(len(re.findall(r"sha256 [0-9a-f]{64}", texto)), 2)

    @classmethod
    def setUpClass(cls):
        cls.docs = render("complementos")

    def test_local_path_es_la_clase_por_defecto(self):
        clase = uno("complementos", "StorageClass", "local-path")
        self.assertEqual(clase["metadata"]["annotations"]["storageclass.kubernetes.io/is-default-class"], "true")

    def test_metrics_server_acepta_el_certificado_del_kubelet(self):
        args = plantilla(uno("complementos", "Deployment", "metrics-server"))["containers"][0]["args"]
        self.assertIn("--kubelet-insecure-tls", args)
        self.assertEqual(args.count("--kubelet-insecure-tls"), 1)


class Datos(unittest.TestCase):

    def test_postgres_con_dos_instancias_en_nodos_distintos(self):
        cluster = uno("datos", "Cluster", "postgres")["spec"]
        self.assertEqual(cluster["instances"], 2)
        self.assertEqual(cluster["affinity"]["podAntiAffinityType"], "required")
        self.assertEqual(cluster["affinity"]["topologyKey"], "kubernetes.io/hostname")
        self.assertEqual(cluster["storage"]["storageClass"], "local-path")

    def test_replica_sincrona_que_no_detiene_las_escrituras(self):
        sincrona = uno("datos", "Cluster", "postgres")["spec"]["postgresql"]["synchronous"]
        self.assertEqual((sincrona["method"], sincrona["number"], sincrona["dataDurability"]), ("any", 1, "preferred"))

    def test_misma_version_y_parametros_que_la_fase2(self):
        cluster = uno("datos", "Cluster", "postgres")["spec"]
        f2 = yaml.safe_load_all((FASE2 / "infra/datos/postgres/postgres.yaml").read_text())
        sts = next(d for d in f2 if d and d["kind"] == "StatefulSet")
        imagen_f2 = plantilla(sts)["containers"][0]["image"]  # postgres:18.7-alpine
        self.assertIn(":" + imagen_f2.split(":")[1].split("-")[0] + "-", cluster["imageName"])
        args = plantilla(sts)["containers"][0]["args"]
        parametros_f2 = dict(a.split("=", 1) for a in args if "=" in a)
        self.assertEqual({k: str(v) for k, v in cluster["postgresql"]["parameters"].items()}, parametros_f2)

    def test_ya_no_esta_el_statefulset_de_la_fase2(self):
        self.assertFalse([d for d in render("datos") if d["kind"] == "StatefulSet" and d["metadata"]["name"] == "postgres"])

    def test_nombre_de_la_fase2_lleva_al_primario(self):
        # postgres.datos.svc lo usan scripts de la Fase 2 (verificar-plataforma.sh); el operador lo mueve con el primario
        adicionales = uno("datos", "Cluster", "postgres")["spec"]["managed"]["services"]["additional"]
        self.assertIn(("rw", "postgres"), [(s["selectorType"], s["serviceTemplate"]["metadata"]["name"]) for s in adicionales])
        self.assertFalse([d for d in render("datos") if d["kind"] == "Service" and d["metadata"]["name"] == "postgres"])

    def test_job_de_bases_contra_el_primario(self):
        job = uno("datos", "Job", "postgres-bases")
        self.assertNotIn("ttlSecondsAfterFinished", job["spec"])
        env = entorno(plantilla(job)["containers"][0])
        self.assertEqual(env["PGHOST"]["value"], "postgres-rw.datos.svc.cluster.local")
        self.assertEqual(env["PGUSER"]["valueFrom"]["secretKeyRef"], {"name": "postgres-superuser", "key": "username"})
        self.assertEqual(env["PGPASSWORD"]["valueFrom"]["secretKeyRef"], {"name": "postgres-superuser", "key": "password"})

    def test_job_usa_el_script_de_la_fase2(self):
        job = uno("datos", "Job", "postgres-bases")
        mapa = next(v["configMap"]["name"] for v in plantilla(job)["volumes"] if "configMap" in v)
        cm = uno("datos", "ConfigMap", mapa)
        self.assertEqual(cm["data"]["crear-bases.sh"], (FASE2 / "infra/datos/postgres/crear-bases.sh").read_text())

    def test_redis_ya_no_va_al_nodo_de_datos(self):
        pod = plantilla(uno("datos", "StatefulSet", "redis"))
        self.assertNotIn("nodeSelector", pod)
        self.assertNotIn("tolerations", pod)

    def test_politica_de_red_de_postgres(self):
        politica = uno("datos", "NetworkPolicy", "postgres")["spec"]
        self.assertEqual(politica["podSelector"], {"matchLabels": {"cnpg.io/cluster": "postgres"}})
        puertos = {p["port"] for regla in politica["ingress"] for p in regla["ports"]}
        self.assertEqual(puertos, {5432, 8000, 9187})
        estado = [r for r in politica["ingress"] if r["ports"] == [{"port": 8000, "protocol": "TCP"}]]
        origen = estado[0]["from"]
        self.assertIn({"namespaceSelector": {"matchLabels": {"kubernetes.io/metadata.name": "cnpg-system"}}}, origen)

    def test_pods_cumplen_restricted(self):
        for doc in render("datos"):
            if doc["kind"] not in ("StatefulSet", "Job", "Deployment"):
                continue
            pod = plantilla(doc)
            with self.subTest(doc["metadata"]["name"]):
                self.assertTrue(pod["securityContext"]["runAsNonRoot"])
                self.assertEqual(pod["securityContext"]["seccompProfile"]["type"], "RuntimeDefault")
                for c in pod["containers"]:
                    self.assertFalse(c["securityContext"]["allowPrivilegeEscalation"])
                    self.assertEqual(c["securityContext"]["capabilities"]["drop"], ["ALL"])


class Kafka(unittest.TestCase):

    def test_brokers_solo_en_los_workers(self):
        pool = uno("kafka", "KafkaNodePool", "doble")["spec"]
        self.assertEqual(pool["replicas"], 3)
        self.assertNotIn("tolerations", pool["template"]["pod"])
        anti = pool["template"]["pod"]["affinity"]["podAntiAffinity"]["requiredDuringSchedulingIgnoredDuringExecution"]
        self.assertEqual(anti[0]["topologyKey"], "kubernetes.io/hostname")

    def test_operador_de_topicos_sin_tolerancia_al_control(self):
        kafka = uno("kafka", "Kafka", "ticketera")["spec"]
        self.assertNotIn("tolerations", kafka["entityOperator"].get("template", {}).get("pod", {}))

    def test_durabilidad_de_la_fase2(self):
        config = uno("kafka", "Kafka", "ticketera")["spec"]["kafka"]["config"]
        self.assertEqual((config["default.replication.factor"], config["min.insync.replicas"]), (3, 2))
        self.assertFalse(config["unclean.leader.election.enable"])

    def test_mismos_topicos_que_la_fase2(self):
        f2 = [d["metadata"]["name"] for d in yaml.safe_load_all((FASE2 / "infra/strimzi/topicos.yaml").read_text()) if d]
        f3 = [d["metadata"]["name"] for d in render("kafka") if d["kind"] == "KafkaTopic"]
        self.assertEqual(sorted(f3), sorted(f2))


class Esquemas(unittest.TestCase):

    def test_schema_registry_igual_que_la_fase2(self):
        f2 = next(d for d in yaml.safe_load_all((FASE2 / "infra/plataforma/schema-registry.yaml").read_text())
                  if d and d["kind"] == "Deployment")
        self.assertEqual(uno("esquemas", "Deployment", "schema-registry")["spec"], f2["spec"])

    def test_job_de_registro_se_conserva(self):
        job = uno("esquemas", "Job", "registrar-esquemas")
        self.assertNotIn("ttlSecondsAfterFinished", job["spec"])
        mapas = {v["name"]: v["configMap"]["name"] for v in plantilla(job)["volumes"]}
        avro = uno("esquemas", "ConfigMap", mapas["esquemas"])
        self.assertEqual(sorted(avro["data"]), sorted(p.name for p in (FASE2 / "avro").glob("*.avsc")))
        uno("esquemas", "ConfigMap", mapas["script"])


class Keycloak(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.dep = uno("keycloak", "Deployment", "keycloak")
        cls.env = entorno(plantilla(cls.dep)["containers"][0])

    def test_sin_nodeport(self):
        tipos = [d["spec"].get("type", "ClusterIP") for d in render("keycloak") if d["kind"] == "Service"]
        self.assertEqual(tipos, ["ClusterIP"])

    def test_detras_de_traefik(self):
        self.assertEqual(self.env["KC_PROXY_HEADERS"]["value"], "xforwarded")

    def test_base_en_el_primario(self):
        self.assertEqual(self.env["KC_DB_URL"]["value"],
                         "jdbc:postgresql://postgres-rw.datos.svc.cluster.local:5432/keycloak")

    def test_dos_replicas_y_realm_de_la_fase2(self):
        self.assertEqual(self.dep["spec"]["replicas"], 2)
        realm = uno("keycloak", "ConfigMap", "keycloak-realm")
        self.assertEqual(realm["data"]["ticketera-realm.json"],
                         (FASE2 / "keycloak/import/ticketera-realm.json").read_text())


class Mlflow(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.dep = uno("mlflow", "Deployment", "mlflow")
        cls.pod = plantilla(cls.dep)
        cls.env = entorno(cls.pod["containers"][0])

    def test_imagen_fija_con_driver_de_postgres(self):
        self.assertRegex(self.pod["containers"][0]["image"], r"^ghcr\.io/mlflow/mlflow:v\d+\.\d+\.\d+-full$")

    def test_contrasena_fuera_de_la_uri(self):
        uri = self.env["MLFLOW_BACKEND_STORE_URI"]["value"]
        self.assertEqual(uri, "postgresql+psycopg2://mlflow@postgres-rw.datos.svc.cluster.local:5432/mlflow")
        self.assertEqual(self.env["PGPASSWORD"]["valueFrom"]["secretKeyRef"], {"name": "mlflow-bd", "key": "password"})

    def test_acepta_el_nombre_del_service(self):
        hosts = self.env["MLFLOW_SERVER_ALLOWED_HOSTS"]["value"].split(",")
        for h in ("mlflow.plataforma.svc.cluster.local:5000", "localhost:5000"):
            self.assertTrue(any(h == p or (p.endswith(":*") and h.startswith(p[:-1])) for p in hosts), h)

    def test_artefactos_en_volumen_persistente(self):
        self.assertEqual(self.dep["spec"]["strategy"]["type"], "Recreate")
        pvc = uno("mlflow", "PersistentVolumeClaim", "mlflow-artefactos")
        self.assertEqual(pvc["spec"]["storageClassName"], "local-path")
        self.assertEqual(self.env["MLFLOW_ARTIFACTS_DESTINATION"]["value"], "/mlflow/artefactos")

    def test_solo_desde_dentro_del_cluster(self):
        servicio = uno("mlflow", "Service", "mlflow")
        self.assertEqual(servicio["spec"].get("type", "ClusterIP"), "ClusterIP")
        politica = uno("mlflow", "NetworkPolicy", "mlflow")["spec"]
        self.assertEqual(politica["policyTypes"], ["Ingress"])

    def test_pod_restricted(self):
        self.assertTrue(self.pod["securityContext"]["runAsNonRoot"])
        c = self.pod["containers"][0]["securityContext"]
        self.assertTrue(c["readOnlyRootFilesystem"])
        self.assertEqual(c["capabilities"]["drop"], ["ALL"])

    def test_sin_ejecutor_de_trabajos(self):
        # Activo por defecto: levanta un proceso por tipo de trabajo de GenAI y pasa de 1 GiB
        self.assertEqual(self.env["MLFLOW_SERVER_ENABLE_JOB_EXECUTION"]["value"], "false")

    def test_un_solo_proceso_de_uvicorn(self):
        args = self.pod["containers"][0]["args"]
        self.assertEqual(args[args.index("--workers") + 1], "1")

    def test_memoria_reservada_cubre_el_consumo(self):
        recursos = self.pod["containers"][0]["resources"]
        reservada, limite = mib(recursos["requests"]["memory"]), mib(recursos["limits"]["memory"])
        # Consumo medido por Aplicación con un proceso y sin ejecutor: unos 410 MiB
        self.assertGreaterEqual(reservada, 410)
        self.assertGreaterEqual(limite, 2 * reservada)


class Monitoreo(unittest.TestCase):

    def test_prometheus_lee_las_dos_instancias_de_postgres(self):
        monitor = uno("monitoreo", "PodMonitor", "postgres")
        self.assertEqual(monitor["metadata"]["namespace"], "observabilidad")
        self.assertEqual(monitor["spec"]["selector"], {"matchLabels": {"cnpg.io/cluster": "postgres"}})
        self.assertEqual(monitor["spec"]["namespaceSelector"], {"matchNames": ["datos"]})
        self.assertEqual([e["port"] for e in monitor["spec"]["podMetricsEndpoints"]], ["metrics"])

    def test_la_politica_de_red_deja_pasar_a_prometheus(self):
        politica = uno("datos", "NetworkPolicy", "postgres")["spec"]
        metricas = [r for r in politica["ingress"] if {"port": 9187, "protocol": "TCP"} in r["ports"]]
        self.assertIn({"namespaceSelector": {"matchLabels": {"kubernetes.io/metadata.name": "observabilidad"}}},
                      metricas[0]["from"])


class General(unittest.TestCase):

    def test_ningun_secreto_en_el_repo(self):
        for capa in CAPAS:
            with self.subTest(capa):
                self.assertFalse([d for d in render(capa) if d["kind"] == "Secret"])

    def test_imagenes_con_version(self):
        for capa in CAPAS:
            for doc in render(capa):
                if doc["kind"] not in ("Deployment", "StatefulSet", "Job", "DaemonSet"):
                    continue
                for c in plantilla(doc)["containers"] + plantilla(doc).get("initContainers", []):
                    with self.subTest(f"{capa}/{doc['metadata']['name']}/{c['name']}"):
                        self.assertRegex(c["image"], r":[^:]*\d")
                        self.assertNotIn(":latest", c["image"])


if __name__ == "__main__":
    unittest.main()
