# test_instalar prueba instalar.sh con kubectl y helm falsos: orden, Secrets sin exponer y datos de la instalación

import base64
import re

from falsos import JENKINS, RAIZ, Entorno

# VALORES son datos de una instalación de prueba, sin relación con un proyecto real
VALORES = {
    "REGISTRO_IMAGENES": "us-central1-docker.pkg.dev/proyecto-prueba/t23-imagenes",
    "CUENTA_SERVICIO": "t23-jenkins@proyecto-prueba.iam.gserviceaccount.com",
    "AUDIENCIA": "//iam.googleapis.com/projects/123456/locations/global/workloadIdentityPools/t23-cluster/providers/kubernetes",
    "REPOSITORIO_GIT": "https://github.com/organizacion/repositorio.git",
    "JENKINS_GITHUB_USUARIO": "lector",
    "JENKINS_GITHUB_TOKEN": "token-secreto-de-prueba",
    "JENKINS_ADMIN_CONTRASENA": "clave-admin-de-prueba",
}


# PruebasInstalar cubre la instalación del controller, sus permisos y sus Secrets
class PruebasInstalar(Entorno):

    # archivo escribe el archivo de variables de la instalación y devuelve su ruta
    def archivo(self, **cambios):
        datos = dict(VALORES)
        datos.update(cambios)
        ruta = self.tmp / "jenkins.env"
        ruta.write_text("".join("%s=%s\n" % (k, v) for k, v in datos.items() if v is not None))
        return ruta

    # instalar corre instalar.sh con los argumentos dados
    def instalar(self, *args, **extra):
        return self.correr("instalar.sh", *args, **extra)

    # todo_el_texto junta argumentos y entradas de todas las llamadas para buscar valores filtrados
    def todo_el_texto(self):
        return "\n".join(" ".join(l["args"]) + "\n" + l.get("entrada", "") for l in self.llamadas_de())

    # test_aplica_permisos_red_y_chart_en_orden con el RBAC de la Fase 2 desde su ruta
    def test_aplica_permisos_red_y_chart_en_orden(self):
        self.assertExito(self.instalar(str(self.archivo())))
        aplicados = [l["args"][2] for l in self.llamadas_de("kubectl") if l["args"][:2] == ["apply", "-f"]]
        self.assertEqual(aplicados[:2], [str(RAIZ / "fase2" / "infra" / "k8s" / "rbac-jenkins.yaml"),
                                         str(JENKINS / "ci.yaml")])
        self.assertEqual(aplicados[2:], ["-", "-"])
        helm = self.llamadas_de("helm")
        self.assertEqual(len(helm), 1)
        args = helm[0]["args"]
        self.assertEqual(args[:4], ["upgrade", "--install", "jenkins", "jenkins"])
        self.assertEqual(args[args.index("--version") + 1], "5.15.18")
        self.assertEqual(args[args.index("-n") + 1], "plataforma")
        self.assertIn("agentes.ci=%s" % (JENKINS / "agente-ci.yaml"), args)
        self.assertIn("agentes.despliegue=%s" % (RAIZ / "fase2" / "infra" / "jenkins" / "agente-despliegue.yaml"), args)

    # test_datos_de_la_instalacion_van_en_un_archivo_temporal y no en el repositorio ni en los argumentos
    def test_datos_de_la_instalacion_van_en_un_archivo_temporal(self):
        self.assertExito(self.instalar(str(self.archivo())))
        llamada = self.llamadas_de("helm")[0]
        ajustes = [c for r, c in llamada["archivos"].items() if r.endswith("ajustes.yaml")]
        self.assertEqual(len(ajustes), 1)
        for clave, variable in (("registro", "REGISTRO_IMAGENES"), ("cuenta", "CUENTA_SERVICIO"),
                                ("audiencia", "AUDIENCIA"), ("repositorio", "REPOSITORIO_GIT")):
            self.assertIn('  %s: "%s"' % (clave, VALORES[variable]), ajustes[0])
        self.assertNotIn(VALORES["AUDIENCIA"], " ".join(llamada["args"]))
        self.assertEqual(list(self.tmp.glob("tmp*")), [])

    # test_secrets_por_la_entrada sin valores en los argumentos ni en la salida
    def test_secrets_por_la_entrada(self):
        proceso = self.instalar(str(self.archivo()))
        self.assertExito(proceso)
        argumentos = " ".join(" ".join(l["args"]) for l in self.llamadas_de())
        for secreto in ("JENKINS_GITHUB_TOKEN", "JENKINS_ADMIN_CONTRASENA"):
            self.assertNotIn(VALORES[secreto], argumentos)
            self.assertNotIn(VALORES[secreto], proceso.stdout + proceso.stderr)
        entradas = [l["entrada"] for l in self.llamadas_de("kubectl") if l["entrada"]]
        codificado = base64.b64encode(VALORES["JENKINS_GITHUB_TOKEN"].encode()).decode()
        self.assertTrue(any("name: jenkins-credenciales" in e and codificado in e for e in entradas))
        self.assertFalse(any("registro-token" in e for e in entradas))

    # test_conserva_secrets_existentes sin --rotar
    def test_conserva_secrets_existentes(self):
        proceso = self.instalar(str(self.archivo()), FALSO_KUBECTL_SECRETOS="jenkins-admin jenkins-credenciales")
        self.assertExito(proceso)
        self.assertEqual([l for l in self.llamadas_de("kubectl") if l["entrada"]], [])
        self.assertIn("plataforma/jenkins-admin ya existe: se conserva", proceso.stdout)
        self.assertFalse(any("rollout" in l["args"] for l in self.llamadas_de("kubectl")))

    # test_rotar_reemplaza_y_reinicia para que JCasC lea los Secrets nuevos
    def test_rotar_reemplaza_y_reinicia(self):
        proceso = self.instalar("--rotar", str(self.archivo()), FALSO_KUBECTL_SECRETOS="jenkins-admin jenkins-credenciales")
        self.assertExito(proceso)
        self.assertEqual(len([l for l in self.llamadas_de("kubectl") if l["entrada"]]), 2)
        self.assertTrue(any(l["args"][:3] == ["-n", "plataforma", "rollout"] for l in self.llamadas_de("kubectl")))

    # test_contrasena_obligatoria corta antes de tocar el clúster aunque el Secret ya exista
    def test_contrasena_obligatoria(self):
        for vacia in (None, ""):
            with self.subTest(vacia=vacia):
                self.llamadas.write_text("")
                proceso = self.instalar(str(self.archivo(JENKINS_ADMIN_CONTRASENA=vacia)),
                                        FALSO_KUBECTL_SECRETOS="jenkins-admin jenkins-credenciales")
                self.assertEqual(proceso.returncode, 2)
                self.assertIn("Falta JENKINS_ADMIN_CONTRASENA", proceso.stderr)
                self.assertNotIn(VALORES["JENKINS_GITHUB_TOKEN"], proceso.stdout + proceso.stderr)
                self.assertEqual(self.llamadas_de(), [])

    # test_usa_la_contrasena_del_archivo sin cambiarla ni generar otra
    def test_usa_la_contrasena_del_archivo(self):
        self.assertExito(self.instalar(str(self.archivo())))
        admin = [l["entrada"] for l in self.llamadas_de("kubectl") if "name: jenkins-admin" in l["entrada"]][0]
        clave = re.search(r"jenkins-admin-password: (\S+)", admin).group(1)
        self.assertEqual(base64.b64decode(clave).decode(), VALORES["JENKINS_ADMIN_CONTRASENA"])
        usuario = re.search(r"jenkins-admin-user: (\S+)", admin).group(1)
        self.assertEqual(base64.b64decode(usuario).decode(), "admin")

    # test_falta_una_variable y no toca el clúster
    def test_falta_una_variable(self):
        for variable in ("REGISTRO_IMAGENES", "CUENTA_SERVICIO", "AUDIENCIA", "REPOSITORIO_GIT",
                         "JENKINS_GITHUB_USUARIO", "JENKINS_GITHUB_TOKEN", "JENKINS_ADMIN_CONTRASENA"):
            with self.subTest(variable=variable):
                self.llamadas.write_text("")
                proceso = self.instalar(str(self.archivo(**{variable: None})))
                self.assertEqual(proceso.returncode, 2)
                self.assertIn("Falta " + variable, proceso.stderr)
                self.assertEqual(self.llamadas_de(), [])

    # test_rechaza_valores_mal_formados sin mostrarlos
    def test_rechaza_valores_mal_formados(self):
        casos = {"REGISTRO_IMAGENES": "ghcr.io/cuenta", "AUDIENCIA": "kubernetes",
                 "CUENTA_SERVICIO": "cuenta-sin-dominio", "REPOSITORIO_GIT": "git@github.com:org/repo.git",
                 "JENKINS_GITHUB_TOKEN": "con espacio", "JENKINS_ADMIN_CONTRASENA": "clave con espacio",
                 "JENKINS_ADMIN_USUARIO": "usuario/raro"}
        for variable, valor in casos.items():
            with self.subTest(variable=variable):
                proceso = self.instalar(str(self.archivo(**{variable: "'%s'" % valor})))
                self.assertEqual(proceso.returncode, 2)
                self.assertIn(variable + " no tiene la forma esperada", proceso.stderr)
                self.assertNotIn(valor, proceso.stderr)
        self.assertEqual(self.llamadas_de(), [])

    # test_sin_archivo explica cómo crearlo
    def test_sin_archivo(self):
        proceso = self.instalar(str(self.tmp / "no-existe.env"))
        self.assertEqual(proceso.returncode, 2)
        self.assertIn("jenkins.env.ejemplo", proceso.stderr)

    # test_sin_namespaces corta antes de aplicar nada
    def test_sin_namespaces(self):
        proceso = self.instalar(str(self.archivo()), FALSO_KUBECTL_SIN_NAMESPACES="si")
        self.assertNotEqual(proceso.returncode, 0)
        self.assertFalse(any(l["args"][0] == "apply" for l in self.llamadas_de("kubectl")))
        self.assertEqual(self.llamadas_de("helm"), [])

    # test_plantilla_sin_valores y con las mismas variables que valida instalar.sh
    def test_plantilla_sin_valores(self):
        plantilla = (JENKINS / "jenkins.env.ejemplo").read_text()
        variables = dict(re.findall(r"^([A-Z_]+)=(.*)$", plantilla, re.M))
        self.assertEqual(set(variables), set(VALORES) | {"JENKINS_ADMIN_USUARIO"})
        self.assertEqual({k: v for k, v in variables.items() if v}, {"JENKINS_ADMIN_USUARIO": "admin"})
        self.assertIn("jenkins.env", (JENKINS / ".gitignore").read_text().split())

    # test_valores_del_controller sin nodo fijo, con el pipeline de la Fase 3 y la audiencia reemplazada
    def test_valores_del_controller(self):
        valores = (JENKINS / "valores.yaml").read_text()
        self.assertNotIn("nodeSelector", valores)
        self.assertNotIn("tolerations", valores)
        self.assertIn("scriptPath('fase3/Jenkinsfile')", valores)
        self.assertIn("periodicFolderTrigger", valores)
        self.assertIn('replace "__AUDIENCIA__"', valores)
        self.assertIn("disableDefaultAgent: true", valores)
        self.assertNotIn("registro-token", valores)
