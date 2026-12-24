# test_instalar prueba instalar.sh con kubectl y helm falsos: datos obligatorios, orden, Secrets e idempotencia

import base64

from falsos import Entorno

# CONTRASENA es una contraseña de prueba que nunca debe aparecer en argumentos ni en la salida
CONTRASENA = "clave-grafana-de-prueba"

# CORREO son datos de correo de prueba con dominios reservados
CORREO = {
    "CORREO_REMITENTE": "alertas@ejemplo.invalid",
    "CORREO_CONTRASENA_APLICACION": "abcd efgh ijkl mnop",
    "CORREO_DESTINATARIOS": "uno@ejemplo.invalid,dos@ejemplo.invalid",
}

# PLANTILLA_ALERTMANAGER es una configuración mínima con los marcadores que reemplaza instalar.sh
PLANTILLA_ALERTMANAGER = """global:
  smtp_smarthost: __CORREO_SMTP__
  smtp_from: __CORREO_REMITENTE__
receivers:
  - name: correo
    email_configs:
      - to: __CORREO_DESTINATARIOS__
"""

# VERSIONES son las versiones fijas que debe pedir instalar.sh a helm
VERSIONES = {"monitoreo": "96.9.5", "loki": "7.8.0", "alloy": "1.17.0", "jaeger": "4.13.1",
             "otel-collector": "0.185.0"}


# PruebasInstalar cubre la instalación del stack, sus Secrets y las carpetas opcionales
class PruebasInstalar(Entorno):

    # archivo escribe el archivo de la instalación y devuelve su ruta; un valor None deja la variable fuera
    def archivo(self, **valores):
        datos = {"GRAFANA_ADMIN_CONTRASENA": CONTRASENA}
        datos.update(valores)
        ruta = self.tmp / "observabilidad.env"
        ruta.write_text("".join("%s='%s'\n" % (k, v) for k, v in datos.items() if v is not None))
        return ruta

    # con_alertmanager agrega a la copia una configuración de Alertmanager por correo
    def con_alertmanager(self):
        carpeta = self.dir / "alertmanager"
        carpeta.mkdir()
        (carpeta / "alertmanager.yaml").write_text(PLANTILLA_ALERTMANAGER)
        (carpeta / "ticketera.tmpl").write_text('{{ define "asunto" }}x{{ end }}\n')
        (carpeta / "valores.yaml").write_text("alertmanager: {}\n")

    # secrets devuelve los manifiestos de Secret que recibió kubectl apply por la entrada
    def secrets(self):
        return [l["entrada"] for l in self.llamadas_de("kubectl") if l["entrada"].startswith("apiVersion: v1\nkind: Secret")]

    # releases devuelve los releases de helm en el orden en que se instalaron
    def releases(self):
        return [l["args"][2] for l in self.llamadas_de("helm")]

    # todo_el_texto junta argumentos y entradas de todas las llamadas
    def todo_el_texto(self):
        return "\n".join(" ".join(l["args"]) + "\n" + l.get("entrada", "") for l in self.llamadas_de())

    # test_sin_contrasena_corta_antes_de_tocar_el_cluster y nombra la variable que falta
    def test_sin_contrasena_corta_antes_de_tocar_el_cluster(self):
        proceso = self.correr(str(self.archivo(GRAFANA_ADMIN_CONTRASENA=None)))
        self.assertEqual(proceso.returncode, 2)
        self.assertIn("Falta GRAFANA_ADMIN_CONTRASENA", proceso.stderr)
        self.assertEqual(self.llamadas_de(), [])

    # test_contrasena_con_espacios_se_rechaza sin mostrarla
    def test_contrasena_con_espacios_se_rechaza(self):
        proceso = self.correr(str(self.archivo(GRAFANA_ADMIN_CONTRASENA="con espacio")))
        self.assertEqual(proceso.returncode, 2)
        self.assertNotIn("con espacio", proceso.stdout + proceso.stderr)
        self.assertEqual(self.llamadas_de(), [])

    # test_sin_archivo_explica_que_copiar y no llama a nada
    def test_sin_archivo_explica_que_copiar(self):
        proceso = self.correr()
        self.assertEqual(proceso.returncode, 2)
        self.assertIn("observabilidad.env.ejemplo", proceso.stderr)
        self.assertEqual(self.llamadas_de(), [])

    # test_sin_namespace_no_crea_nada porque el namespace lo crea la plataforma
    def test_sin_namespace_no_crea_nada(self):
        proceso = self.correr(str(self.archivo()), FALSO_KUBECTL_SIN_NAMESPACE="1")
        self.assertNotEqual(proceso.returncode, 0)
        self.assertEqual(self.secrets(), [])
        self.assertEqual(self.llamadas_de("helm"), [])

    # test_instala_en_orden_con_versiones_fijas y espera cada release
    def test_instala_en_orden_con_versiones_fijas(self):
        self.assertExito(self.correr(str(self.archivo())))
        self.assertEqual(self.releases(), ["monitoreo", "loki", "alloy", "jaeger", "otel-collector"])
        for llamada in self.llamadas_de("helm"):
            args = llamada["args"]
            self.assertEqual(args[:2], ["upgrade", "--install"])
            self.assertEqual(args[args.index("--version") + 1], VERSIONES[args[2]])
            self.assertEqual(args[args.index("-n") + 1], "observabilidad")
            self.assertIn("--wait", args)
        aplicados = [" ".join(l["args"]) for l in self.llamadas_de("kubectl") if l["args"][0] == "apply"]
        self.assertTrue(aplicados[0].startswith("apply -f -"), "primero el Secret de Grafana")
        self.assertTrue(aplicados[1].endswith("grafana/datasources.yaml"))
        self.assertTrue(aplicados[-2].endswith("fase2/infra/observabilidad/podmonitor-kafka.yaml"))
        self.assertTrue(aplicados[-1].endswith("fase2/infra/observabilidad/dashboards"))

    # test_alloy_recibe_su_configuracion_antes_del_chart para que el DaemonSet arranque con ella
    def test_alloy_recibe_su_configuracion_antes_del_chart(self):
        self.assertExito(self.correr(str(self.archivo())))
        orden = [("helm", l["args"][2]) if l["programa"] == "helm" else ("kubectl", " ".join(l["args"]))
                 for l in self.llamadas_de()]
        configmap = next(i for i, (p, a) in enumerate(orden) if "create configmap alloy-config" in a)
        self.assertLess(configmap, orden.index(("helm", "alloy")))
        self.assertGreater(configmap, orden.index(("helm", "loki")))

    # test_la_contrasena_va_por_la_entrada sin aparecer en argumentos ni en la salida
    def test_la_contrasena_va_por_la_entrada(self):
        proceso = self.correr(str(self.archivo()))
        self.assertExito(proceso)
        self.assertNotIn(CONTRASENA, " ".join(" ".join(l["args"]) for l in self.llamadas_de()))
        self.assertNotIn(CONTRASENA, proceso.stdout + proceso.stderr)
        codificada = base64.b64encode(CONTRASENA.encode()).decode()
        self.assertTrue(any("name: grafana-admin" in s and "admin-password: " + codificada in s
                            for s in self.secrets()))
        self.assertTrue(any("admin-user: " + base64.b64encode(b"admin").decode() in s for s in self.secrets()))

    # test_segunda_corrida_conserva_el_secret y vuelve a aplicar los charts sin cambios
    def test_segunda_corrida_conserva_el_secret(self):
        proceso = self.correr(str(self.archivo()), FALSO_KUBECTL_SECRETOS="grafana-admin")
        self.assertExito(proceso)
        self.assertIn("grafana-admin ya existe: se conserva", proceso.stdout)
        self.assertEqual(self.secrets(), [])
        self.assertEqual(len(self.releases()), 5)
        self.assertFalse(any("rollout" in l["args"] for l in self.llamadas_de("kubectl")))

    # test_rotar_reemplaza_el_secret_y_reinicia_grafana para que tome la contraseña nueva
    def test_rotar_reemplaza_el_secret_y_reinicia_grafana(self):
        proceso = self.correr("--rotar", str(self.archivo()), FALSO_KUBECTL_SECRETOS="grafana-admin")
        self.assertExito(proceso)
        self.assertEqual(len(self.secrets()), 1)
        reinicio = [l["args"] for l in self.llamadas_de("kubectl") if "rollout" in l["args"]]
        self.assertEqual(reinicio, [["-n", "observabilidad", "rollout", "restart", "deployment/monitoreo-grafana"]])

    # test_sin_carpetas_opcionales_no_pide_correo y avisa lo que omite
    def test_sin_carpetas_opcionales_no_pide_correo(self):
        proceso = self.correr(str(self.archivo()))
        self.assertExito(proceso)
        self.assertIn("Sin reglas/: se omite", proceso.stdout)
        self.assertIn("Sin dashboards/: se omite", proceso.stdout)
        monitoreo = self.llamadas_de("helm")[0]["args"]
        self.assertFalse(any(a.endswith("alertmanager/valores.yaml") for a in monitoreo))

    # test_reglas_y_dashboards_se_aplican_si_existen con kustomize
    def test_reglas_y_dashboards_se_aplican_si_existen(self):
        for carpeta in ("reglas", "dashboards"):
            (self.dir / carpeta).mkdir()
            (self.dir / carpeta / "kustomization.yaml").write_text("resources: []\n")
        self.assertExito(self.correr(str(self.archivo())))
        kustomize = [l["args"][-1] for l in self.llamadas_de("kubectl") if l["args"][:2] == ["apply", "-k"]]
        self.assertEqual(kustomize[-2:], [str(self.dir / "reglas"), str(self.dir / "dashboards")])

    # test_con_alertmanager_el_correo_es_obligatorio y corta antes de tocar el clúster
    def test_con_alertmanager_el_correo_es_obligatorio(self):
        self.con_alertmanager()
        for falta in CORREO:
            with self.subTest(falta=falta):
                self.llamadas.write_text("")
                datos = dict(CORREO)
                datos[falta] = None
                proceso = self.correr(str(self.archivo(**datos)))
                self.assertEqual(proceso.returncode, 2)
                self.assertIn("Falta " + falta, proceso.stderr)
                self.assertEqual(self.llamadas_de(), [])

    # test_destinatarios_mal_escritos_se_rechazan sin mostrar el valor
    def test_destinatarios_mal_escritos_se_rechazan(self):
        self.con_alertmanager()
        datos = dict(CORREO, CORREO_DESTINATARIOS="uno@ejemplo.invalid;dos")
        proceso = self.correr(str(self.archivo(**datos)))
        self.assertEqual(proceso.returncode, 2)
        self.assertIn("CORREO_DESTINATARIOS no tiene la forma esperada", proceso.stderr)
        self.assertNotIn("dos", proceso.stderr.replace("CORREO_DESTINATARIOS", ""))
        self.assertEqual(self.llamadas_de(), [])

    # test_con_alertmanager_arma_los_secrets_del_correo sin la contraseña en argumentos ni en archivos temporales
    def test_con_alertmanager_arma_los_secrets_del_correo(self):
        self.con_alertmanager()
        proceso = self.correr(str(self.archivo(**CORREO)))
        self.assertExito(proceso)
        secretos = {s.split("name: ", 1)[1].split("\n", 1)[0]: s for s in self.secrets()}
        self.assertEqual(sorted(secretos), ["alertmanager-correo", "alertmanager-ticketera", "grafana-admin"])
        sin_espacios = base64.b64encode(b"abcdefghijklmnop").decode()
        self.assertIn("contrasena: " + sin_espacios, secretos["alertmanager-correo"])
        linea = next(l for l in secretos["alertmanager-ticketera"].splitlines() if "alertmanager.yaml:" in l)
        configuracion = base64.b64decode(linea.split(": ", 1)[1]).decode()
        self.assertIn("smtp_smarthost: smtp.gmail.com:587", configuracion)
        self.assertIn("smtp_from: alertas@ejemplo.invalid", configuracion)
        self.assertIn("to: uno@ejemplo.invalid,dos@ejemplo.invalid", configuracion)
        self.assertNotIn("__CORREO", configuracion)
        self.assertNotIn("abcd", configuracion)
        self.assertNotIn("abcd", self.todo_el_texto().replace(sin_espacios, ""))
        self.assertNotIn("abcd", proceso.stdout + proceso.stderr)
        monitoreo = self.llamadas_de("helm")[0]["args"]
        self.assertEqual(monitoreo[-7:-5], ["-f", str(self.dir / "alertmanager" / "valores.yaml")])
        self.assertEqual(list((self.tmp / "temporal").iterdir()), [], "no quedan archivos temporales")

    # test_el_secret_de_la_configuracion_se_reaplica_siempre y la contraseña del correo se conserva
    def test_el_secret_de_la_configuracion_se_reaplica_siempre(self):
        self.con_alertmanager()
        proceso = self.correr(str(self.archivo(**CORREO)),
                              FALSO_KUBECTL_SECRETOS="grafana-admin alertmanager-correo alertmanager-ticketera")
        self.assertExito(proceso)
        nombres = [s.split("name: ", 1)[1].split("\n", 1)[0] for s in self.secrets()]
        self.assertEqual(nombres, ["alertmanager-ticketera"])

    # test_otro_servidor_smtp_se_respeta cuando el archivo lo indica
    def test_otro_servidor_smtp_se_respeta(self):
        self.con_alertmanager()
        self.assertExito(self.correr(str(self.archivo(CORREO_SMTP="smtp.ejemplo.invalid:2587", **CORREO))))
        secreto = next(s for s in self.secrets() if "name: alertmanager-ticketera" in s)
        linea = next(l for l in secreto.splitlines() if "alertmanager.yaml:" in l)
        self.assertIn("smtp_smarthost: smtp.ejemplo.invalid:2587", base64.b64decode(linea.split(": ", 1)[1]).decode())

    # test_una_falla_de_helm_detiene_la_instalacion sin seguir con los demás releases
    def test_una_falla_de_helm_detiene_la_instalacion(self):
        proceso = self.correr(str(self.archivo()), FALSO_HELM_FALLA="loki")
        self.assertNotEqual(proceso.returncode, 0)
        self.assertEqual(self.releases(), ["monitoreo", "loki"])
