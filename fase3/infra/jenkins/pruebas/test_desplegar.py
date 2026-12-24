# test_desplegar prueba desplegar.sh con helm y curl falsos: orden, valores, vuelta atrás y prueba de humo

from falsos import JENKINS, Entorno

# ETIQUETA es una etiqueta válida de 12 caracteres
ETIQUETA = "0123456789ab"

# REGISTRO es un prefijo de Artifact Registry de prueba
REGISTRO = "us-central1-docker.pkg.dev/proyecto-prueba/t23-imagenes"

# ORDEN son los releases con su namespace, en el orden de instalación
ORDEN = [("pagos", "aplicacion"), ("inventario", "aplicacion"), ("monolito", "aplicacion"),
         ("fachada", "plataforma"), ("cliente-web", "aplicacion"), ("detector", "aplicacion")]


# instalado arma el historial de un release con una revisión desplegada y las anteriores reemplazadas
def instalado(revision):
    filas = [{"revision": r, "status": "superseded"} for r in range(1, revision)]
    return filas + [{"revision": revision, "status": "deployed"}]


# PruebasDesplegar cubre subir, volver, revisar y humo
class PruebasDesplegar(Entorno):

    # desplegar corre desplegar.sh con etiqueta, registro y plazos cortos
    def desplegar(self, paso, **extra):
        variables = dict(ETIQUETA=ETIQUETA, REGISTRO_IMAGENES=REGISTRO, INTENTOS=2, ESPERA=0)
        variables.update(extra)
        return self.correr("desplegar.sh", paso, **variables)

    # helm_de devuelve los argumentos de las llamadas a helm con ese comando
    def helm_de(self, comando):
        return [l["args"] for l in self.llamadas_de("helm") if l["args"][0] == comando]

    # todos_instalados deja los seis releases con una revisión desplegada
    def todos_instalados(self):
        self.releases({"%s/%s" % (ns, n): instalado(3) for n, ns in ORDEN})

    # tearDown comprueba que ninguna prueba desinstale un release
    def tearDown(self):
        self.assertEqual(self.helm_de("uninstall"), [])

    # test_primera_instalacion_en_orden con valores de producción, registro y etiqueta
    def test_primera_instalacion_en_orden(self):
        self.assertExito(self.desplegar("subir"))
        subidas = self.helm_de("upgrade")
        self.assertEqual([(a[2], a[a.index("-n") + 1]) for a in subidas], ORDEN)
        for args in subidas:
            nombre = args[2]
            self.assertIn("--install", args)
            self.assertIn("--wait", args)
            self.assertEqual(args[args.index("-f") + 1], str(JENKINS / "valores" / (nombre + ".yaml")))
            if nombre == "fachada":
                self.assertNotIn("--set", args)
            else:
                self.assertIn("imagen.registro=" + REGISTRO, args)
                self.assertIn("imagen.tag=" + ETIQUETA, args)
        self.assertEqual((self.estado / "revisiones").read_text().split("\n")[:6],
                         ["%s %s 0" % (n, ns) for n, ns in ORDEN])

    # test_anota_la_ultima_revision_desplegada aunque la última del historial haya fallado
    def test_anota_la_ultima_revision_desplegada(self):
        self.todos_instalados()
        historial = instalado(4) + [{"revision": 5, "status": "failed"}]
        estado = self.estado_helm()
        estado["aplicacion/pagos"] = historial
        self.releases(estado)
        self.assertExito(self.desplegar("subir"))
        lineas = (self.estado / "revisiones").read_text().splitlines()
        self.assertEqual(lineas[0], "pagos aplicacion 4")
        self.assertEqual(lineas[3], "fachada plataforma 3")

    # test_error_de_helm_no_es_primera_instalacion y corta antes de tocar nada
    def test_error_de_helm_no_es_primera_instalacion(self):
        self.todos_instalados()
        proceso = self.desplegar("subir", FALSO_HELM_FALLA="history:pagos")
        self.assertNotEqual(proceso.returncode, 0)
        self.assertIn("No se pudo leer el historial de pagos", proceso.stderr)
        self.assertEqual(self.helm_de("upgrade"), [])

    # test_falla_a_mitad_y_vuelve_en_orden_inverso solo con los releases tocados
    def test_falla_a_mitad_y_vuelve_en_orden_inverso(self):
        self.todos_instalados()
        proceso = self.desplegar("subir", FALSO_HELM_FALLA="upgrade:monolito")
        self.assertNotEqual(proceso.returncode, 0)
        self.assertEqual([a[2] for a in self.helm_de("upgrade")], ["pagos", "inventario", "monolito"])
        self.assertExito(self.desplegar("volver"))
        vueltas = [(a[1], a[2]) for a in self.helm_de("rollback")]
        self.assertEqual(vueltas, [("monolito", "3"), ("inventario", "3"), ("pagos", "3")])
        estado = self.estado_helm()
        self.assertEqual(estado["aplicacion/monolito"][-1], {"revision": 5, "status": "deployed", "desde": 3})
        self.assertEqual(len(estado["plataforma/fachada"]), 3)

    # test_humo_fallido_vuelve_los_seis porque todos quedaron actualizados
    def test_humo_fallido_vuelve_los_seis(self):
        self.todos_instalados()
        self.assertExito(self.desplegar("subir"))
        self.reglas_curl([["cliente-web", 503, ""]])
        proceso = self.desplegar("humo")
        self.assertEqual(proceso.returncode, 1)
        self.assertIn("FALLA El cliente web responde después de 2 intentos", proceso.stdout)
        self.assertExito(self.desplegar("volver"))
        self.assertEqual([a[1] for a in self.helm_de("rollback")], [n for n, _ in reversed(ORDEN)])

    # test_primera_instalacion_fallida_queda_instalada sin desinstalar ni volver atrás
    def test_primera_instalacion_fallida_queda_instalada(self):
        estado = {"%s/%s" % (ns, n): instalado(2) for n, ns in ORDEN if n != "cliente-web"}
        self.releases(estado)
        self.assertNotEqual(self.desplegar("subir", FALSO_HELM_FALLA="upgrade:cliente-web").returncode, 0)
        proceso = self.desplegar("volver")
        self.assertExito(proceso)
        self.assertIn("cliente-web: primera instalación, no hay revisión anterior", proceso.stdout)
        self.assertEqual([a[1] for a in self.helm_de("rollback")], ["fachada", "monolito", "inventario", "pagos"])
        self.assertEqual(self.estado_helm()["aplicacion/cliente-web"][-1]["status"], "failed")

    # test_no_vuelve_un_release_que_no_cambio porque helm falló antes de crear una revisión
    def test_no_vuelve_un_release_que_no_cambio(self):
        self.todos_instalados()
        (self.estado).mkdir()
        (self.estado / "revisiones").write_text("pagos aplicacion 3\ninventario aplicacion 2\n")
        proceso = self.desplegar("volver")
        self.assertExito(proceso)
        self.assertIn("pagos: sigue en la revisión 3", proceso.stdout)
        self.assertEqual([(a[1], a[2]) for a in self.helm_de("rollback")], [("inventario", "2")])

    # test_sigue_si_una_vuelta_falla y termina con error para que se revise a mano
    def test_sigue_si_una_vuelta_falla(self):
        self.todos_instalados()
        self.assertExito(self.desplegar("subir"))
        proceso = self.desplegar("volver", FALSO_HELM_FALLA="rollback:fachada")
        self.assertEqual(proceso.returncode, 1)
        self.assertIn("FALLA la vuelta atrás de fachada", proceso.stderr)
        self.assertEqual(len(self.helm_de("rollback")), 6)

    # test_volver_sin_estado no hace nada si subir no llegó a correr
    def test_volver_sin_estado(self):
        proceso = self.desplegar("volver")
        self.assertExito(proceso)
        self.assertEqual(self.llamadas_de("helm"), [])

    # test_revisar_no_toca_el_cluster y usa los mismos valores que subir
    def test_revisar_no_toca_el_cluster(self):
        self.assertExito(self.desplegar("revisar", REGISTRO_IMAGENES=""))
        comandos = {a[0] for a in self.helm_de("lint") + self.helm_de("template")}
        self.assertEqual(comandos, {"lint", "template"})
        self.assertEqual(len(self.helm_de("lint")), 6)
        self.assertTrue(all("--strict" in a for a in self.helm_de("lint")))
        self.assertEqual(self.helm_de("upgrade") + self.helm_de("history") + self.helm_de("rollback"), [])
        for args in self.helm_de("template"):
            self.assertIn("monitoring.coreos.com/v1", args)

    # test_humo_pasa con las dos direcciones respondiendo
    def test_humo_pasa(self):
        self.reglas_curl([["cliente-web", 200, "<html>"], ["detector", 200, "{}"]])
        proceso = self.desplegar("humo")
        self.assertExito(proceso)
        self.assertIn("PASA  El detector está listo", proceso.stdout)

    # test_subir_valida_etiqueta antes de llamar a helm
    def test_subir_valida_etiqueta(self):
        self.assertNotEqual(self.desplegar("subir", ETIQUETA="corta").returncode, 0)
        self.assertNotEqual(self.desplegar("subir", REGISTRO_IMAGENES="").returncode, 0)
        self.assertEqual(self.desplegar("otro").returncode, 2)
        self.assertEqual(self.llamadas_de("helm"), [])

    # test_valores_del_corte que en la Fase 2 solo existían en el clúster
    def test_valores_del_corte(self):
        valores = {n: (JENKINS / "valores" / (n + ".yaml")).read_text() for n, _ in ORDEN}
        self.assertIn("TICKETERA_PAGOS_DESTINO: grpc", valores["monolito"])
        self.assertIn("TICKETERA_INVENTARIO_DESTINO: grpc", valores["monolito"])
        self.assertRegex(valores["fachada"], r"obtenerDisponibilidad:\n\s+destino: inventario")
        self.assertRegex(valores["fachada"], r"reservarAsiento:\n\s+destino: inventario")
        self.assertRegex(valores["inventario"], r"sembrar:\n\s+habilitado: true")
        for nombre, texto in valores.items():
            if nombre != "fachada":
                self.assertIn("secretosDescarga: []", texto, nombre)
