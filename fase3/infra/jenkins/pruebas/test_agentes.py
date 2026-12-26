# test_agentes revisa los pods de agente y el namespace ci sin clúster, leyendo los YAML como texto

import re
import unittest

from falsos import JENKINS, RAIZ

# RECURSOS reconoce una línea de requests o limits escrita en una sola línea
RECURSOS = re.compile(r"^\s*(requests|limits): \{ cpu: ([0-9.]+m?|\"[0-9.]+\"), memory: ([0-9]+)(Mi|Gi) \}")


# milicpu convierte una cantidad de CPU de Kubernetes a milésimas
def milicpu(texto):
    texto = texto.strip('"')
    return int(texto[:-1]) if texto.endswith("m") else int(float(texto) * 1000)


# megas convierte una cantidad de memoria a MiB
def megas(numero, unidad):
    return int(numero) * (1024 if unidad == "Gi" else 1)


# sumar devuelve CPU y memoria totales de requests y de limits de un pod
def sumar(texto):
    total = {"requests": [0, 0], "limits": [0, 0]}
    for linea in texto.splitlines():
        m = RECURSOS.match(linea)
        if m:
            total[m.group(1)][0] += milicpu(m.group(2))
            total[m.group(1)][1] += megas(m.group(3), m.group(4))
    return total


# carpeta_servicios lee la carpeta de los servicios del único lugar donde se define
def carpeta_servicios():
    texto = (JENKINS / "carpeta-servicios.env").read_text()
    return re.search(r"^CARPETA_SERVICIOS=(\S+)$", texto, re.M).group(1)


# PruebasAgentes cubre las reglas de ubicación, CPU, token y red de los agentes
class PruebasAgentes(unittest.TestCase):

    # setUp lee los YAML una vez por prueba
    def setUp(self):
        self.ci = (JENKINS / "agente-ci.yaml").read_text()
        self.namespace = (JENKINS / "ci.yaml").read_text()
        self.despliegue = (RAIZ / carpeta_servicios() / "infra" / "jenkins" / "agente-despliegue.yaml").read_text()

    # test_sin_nodo_de_datos_ni_nodo_de_control en ninguno de los dos agentes
    def test_sin_nodo_de_datos_ni_nodo_de_control(self):
        for nombre, texto in (("ci", self.ci), ("despliegue", self.despliegue)):
            with self.subTest(agente=nombre):
                self.assertNotIn("nodeSelector", texto)
                self.assertNotIn("ticketera.io/datos", texto)
                self.assertNotIn("tolerations", texto)
                self.assertNotIn("control-plane", texto)

    # test_cpu_del_agente_de_ci no reserva más de 500m y cabe en la cuota
    def test_cpu_del_agente_de_ci(self):
        total = sumar(self.ci)
        lineas = [l for l in self.ci.splitlines() if RECURSOS.match(l)]
        self.assertEqual(len(lineas), 10, "cada contenedor lleva requests y limits en una línea")
        self.assertLessEqual(total["requests"][0], 500)
        cuota = dict(re.findall(r"^\s+(requests\.cpu|requests\.memory|limits\.cpu|limits\.memory): \"?([0-9]+[mGi]*)\"?$",
                                self.namespace, re.M))
        self.assertEqual(milicpu(cuota["requests.cpu"]), 500)
        self.assertLessEqual(total["limits"][0], milicpu(cuota["limits.cpu"]))
        self.assertLessEqual(total["requests"][1], megas(cuota["requests.memory"][:-2], cuota["requests.memory"][-2:]))
        self.assertLessEqual(total["limits"][1], megas(cuota["limits.memory"][:-2], cuota["limits.memory"][-2:]))

    # test_token_proyectado con la audiencia que pone la instalación y montado donde lo busca token-registro.sh
    def test_token_proyectado(self):
        self.assertIn("serviceAccountName: agente", self.ci)
        self.assertIn("automountServiceAccountToken: false", self.ci)
        self.assertRegex(self.ci, r"audience: __AUDIENCIA__\n\s+expirationSeconds: 3600\n\s+path: token")
        self.assertIn("mountPath: /var/run/secrets/gcp", self.ci)

    # test_red_de_ci bloquea la VPC y el servidor de metadatos pero deja DNS y el controller
    def test_red_de_ci(self):
        excepciones = re.search(r"except:\n((?:\s+- .+\n?)+)", self.namespace).group(1).split()
        for red in ("10.10.0.0/24", "169.254.0.0/16", "10.32.0.0/16", "10.96.0.0/12"):
            self.assertIn(red, excepciones)
        self.assertIn("cidr: 0.0.0.0/0", self.namespace)
        self.assertIn("k8s-app: kube-dns", self.namespace)
        self.assertIn("{ protocol: UDP, port: 53 }", self.namespace)
        self.assertIn("app.kubernetes.io/component: jenkins-controller", self.namespace)
