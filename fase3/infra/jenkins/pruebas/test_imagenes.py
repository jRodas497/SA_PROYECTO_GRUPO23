# test_imagenes prueba imagenes.sh con curl y docker falsos y con el token-registro.sh real

import os
import stat

from falsos import RAIZ, Entorno

# ETIQUETA es una etiqueta válida de 12 caracteres
ETIQUETA = "0123456789ab"

# REGISTRO es un prefijo de Artifact Registry de prueba
REGISTRO = "us-central1-docker.pkg.dev/proyecto-prueba/t23-imagenes"

# BASE es la ruta de la API del repositorio de prueba
BASE = "artifactregistry.googleapis.com/v1/projects/proyecto-prueba/locations/us-central1/repositories/t23-imagenes"

# NOMBRES son las cinco imágenes en su orden de construcción
NOMBRES = ["monolito", "inventario", "pagos", "cliente-web", "detector"]

# TOKEN_OK son las respuestas de STS e IAM Credentials que entregan un token de acceso
TOKEN_OK = [
    ["sts.googleapis.com", 200, '{"access_token": "federado-1"}'],
    ["generateAccessToken", 200, '{"accessToken": "acceso-1"}'],
]


# PruebasImagenes cubre la consulta al registro, la construcción, el token y la publicación
class PruebasImagenes(Entorno):

    # publicar corre imagenes.sh en modo de publicación con las variables de Artifact Registry
    def publicar(self, paso, **extra):
        variables = dict(ETIQUETA=ETIQUETA, PUBLICAR="si", REGISTRO_IMAGENES=REGISTRO,
                         AUDIENCIA="//iam.googleapis.com/prueba", CUENTA_SERVICIO="jenkins@prueba")
        variables.update(extra)
        return self.correr("imagenes.sh", paso, **variables)

    # registro arma las reglas del curl falso con el código de cada etiqueta y el del repositorio
    def registro(self, codigos, repositorio=200):
        reglas = list(TOKEN_OK)
        for nombre in NOMBRES:
            reglas.append([BASE + "/packages/ticketera-%s/tags/%s" % (nombre, ETIQUETA), codigos.get(nombre, 404), ""])
        reglas.append([BASE, repositorio, ""])
        self.reglas_curl(reglas)

    # faltantes lee la lista que deja revisar
    def faltantes(self):
        return (self.estado / "faltantes").read_text().split()

    # test_revisar_lista_solo_las_que_faltan salta las etiquetas que ya existen
    def test_revisar_lista_solo_las_que_faltan(self):
        self.registro({"monolito": 200, "detector": 200})
        proceso = self.publicar("revisar")
        self.assertExito(proceso)
        self.assertEqual(self.faltantes(), ["inventario", "pagos", "cliente-web"])
        self.assertIn("existe  %s/ticketera-monolito:%s" % (REGISTRO, ETIQUETA), proceso.stdout)

    # test_revisar_manda_el_token_por_la_entrada sin dejarlo en los argumentos de curl
    def test_revisar_manda_el_token_por_la_entrada(self):
        self.registro({})
        self.assertExito(self.publicar("revisar"))
        consultas = [l for l in self.llamadas_de("curl") if BASE in l["url"]]
        self.assertEqual(len(consultas), 6)
        for llamada in consultas:
            self.assertIn("Authorization: Bearer acceso-1", llamada["cabeceras"])
            self.assertNotIn("acceso-1", " ".join(llamada["args"]))

    # test_revisar_falla_sin_respuesta no toma un error de red como imagen faltante
    def test_revisar_falla_sin_respuesta(self):
        self.registro({"pagos": 0})
        proceso = self.publicar("revisar")
        self.assertEqual(proceso.returncode, 1)
        self.assertIn("sin respuesta", proceso.stderr)
        self.assertFalse((self.estado / "faltantes").exists())

    # test_revisar_falla_sin_permiso no toma un 401 o un 403 como imagen faltante
    def test_revisar_falla_sin_permiso(self):
        for codigo in (401, 403):
            with self.subTest(codigo=codigo):
                self.registro({"inventario": codigo})
                proceso = self.publicar("revisar")
                self.assertEqual(proceso.returncode, 1)
                self.assertIn("sin permiso", proceso.stderr)
                self.assertFalse((self.estado / "faltantes").exists())

    # test_revisar_falla_con_error_del_servidor no toma un 500 como imagen faltante
    def test_revisar_falla_con_error_del_servidor(self):
        self.registro({"detector": 503})
        proceso = self.publicar("revisar")
        self.assertEqual(proceso.returncode, 1)
        self.assertIn("respuesta 503", proceso.stderr)

    # test_revisar_exige_el_repositorio para que un prefijo mal escrito no parezca un registro vacío
    def test_revisar_exige_el_repositorio(self):
        self.registro({}, repositorio=404)
        proceso = self.publicar("revisar")
        self.assertEqual(proceso.returncode, 1)
        self.assertIn("revisar REGISTRO_IMAGENES", proceso.stderr)
        self.assertEqual(len([l for l in self.llamadas_de("curl") if "/tags/" in l["url"]]), 0)

    # test_revisar_falla_si_sts_rechaza el token proyectado
    def test_revisar_falla_si_sts_rechaza(self):
        self.reglas_curl([["sts.googleapis.com", 400, '{"error": "invalid_grant"}']])
        proceso = self.publicar("revisar")
        self.assertNotEqual(proceso.returncode, 0)
        self.assertFalse((self.estado / "faltantes").exists())

    # test_sin_publicar_construye_todo sin pedir token ni consultar el registro
    def test_sin_publicar_construye_todo(self):
        proceso = self.correr("imagenes.sh", "revisar", ETIQUETA=ETIQUETA, PUBLICAR="no")
        self.assertExito(proceso)
        self.assertEqual(self.faltantes(), NOMBRES)
        self.assertEqual(self.llamadas_de("curl"), [])
        for paso in ("construir", "token", "publicar"):
            self.assertExito(self.correr("imagenes.sh", paso, ETIQUETA=ETIQUETA, PUBLICAR="no"))
        docker = self.llamadas_de("docker")
        self.assertEqual(len(docker), 5)
        self.assertTrue(all(l["args"][:2] == ["buildx", "build"] for l in docker))

    # test_construir_usa_contexto_y_dockerfile_de_cada_imagen y solo las faltantes
    def test_construir_usa_contexto_y_dockerfile_de_cada_imagen(self):
        self.registro({"monolito": 200, "pagos": 200})
        self.assertExito(self.publicar("revisar"))
        self.assertExito(self.publicar("construir"))
        construidas = {}
        for llamada in self.llamadas_de("docker"):
            args = llamada["args"]
            construidas[args[args.index("--tag") + 1]] = (args[args.index("--file") + 1], args[-1], "--load" in args)
        self.assertEqual(construidas, {
            "%s/ticketera-inventario:%s" % (REGISTRO, ETIQUETA):
                ("fase2/servicios/inventario/Dockerfile", "fase2", True),
            "%s/ticketera-cliente-web:%s" % (REGISTRO, ETIQUETA):
                ("fase3/cliente-web/Dockerfile", "fase3/cliente-web", True),
            "%s/ticketera-detector:%s" % (REGISTRO, ETIQUETA):
                ("fase3/detector/Dockerfile", "fase3/detector", True),
        })

    # test_dockerfiles_existen en las rutas que usa imagenes.sh
    def test_dockerfiles_existen(self):
        for archivo in ("fase2/monolito/Dockerfile", "fase2/servicios/inventario/Dockerfile",
                        "fase2/servicios/pagos/Dockerfile", "fase3/cliente-web/Dockerfile",
                        "fase3/detector/Dockerfile"):
            self.assertTrue((RAIZ / archivo).is_file(), archivo)

    # test_construir_exige_revisar antes, para no construir a ciegas
    def test_construir_exige_revisar(self):
        proceso = self.publicar("construir")
        self.assertEqual(proceso.returncode, 1)
        self.assertIn("primero va imagenes.sh revisar", proceso.stderr)

    # test_construir_falla_si_docker_falla y no sigue con las demás
    def test_construir_falla_si_docker_falla(self):
        self.registro({})
        self.assertExito(self.publicar("revisar"))
        proceso = self.publicar("construir", FALSO_DOCKER_FALLA="buildx")
        self.assertNotEqual(proceso.returncode, 0)
        self.assertEqual(len(self.llamadas_de("docker")), 1)

    # test_token_queda_solo_para_su_dueno y se pide aparte del de revisar
    def test_token_queda_solo_para_su_dueno(self):
        self.registro({})
        self.assertExito(self.publicar("revisar"))
        self.assertExito(self.publicar("token"))
        archivo = self.estado / "token"
        self.assertEqual(archivo.read_text().strip(), "acceso-1")
        self.assertEqual(stat.S_IMODE(os.stat(archivo).st_mode), 0o600)
        pedidos = [l for l in self.llamadas_de("curl") if "generateAccessToken" in l["url"]]
        self.assertEqual(len(pedidos), 2)
        self.assertIn('"lifetime":"1800s"', pedidos[-1]["datos"])

    # test_token_no_se_pide_si_no_falta_nada
    def test_token_no_se_pide_si_no_falta_nada(self):
        self.registro({n: 200 for n in NOMBRES})
        self.assertExito(self.publicar("revisar"))
        antes = len(self.llamadas_de("curl"))
        self.assertExito(self.publicar("token"))
        self.assertEqual(len(self.llamadas_de("curl")), antes)
        self.assertFalse((self.estado / "token").exists())

    # test_token_falla_sin_dejar_archivo cuando IAM Credentials lo niega
    def test_token_falla_sin_dejar_archivo(self):
        self.registro({})
        self.assertExito(self.publicar("revisar"))
        self.reglas_curl([TOKEN_OK[0], ["generateAccessToken", 403, ""]])
        proceso = self.publicar("token")
        self.assertNotEqual(proceso.returncode, 0)
        self.assertEqual(list(self.estado.glob("token*")), [])

    # test_publicar_entra_por_la_entrada_y_borra_el_token antes de subir
    def test_publicar_entra_por_la_entrada_y_borra_el_token(self):
        self.registro({"monolito": 200})
        self.assertExito(self.publicar("revisar"))
        self.assertExito(self.publicar("token"))
        self.assertExito(self.publicar("publicar"))
        docker = self.llamadas_de("docker")
        login = docker[0]
        self.assertEqual(login["args"][:2], ["login", "us-central1-docker.pkg.dev"])
        self.assertIn("oauth2accesstoken", login["args"])
        self.assertNotIn("acceso-1", " ".join(login["args"]))
        self.assertEqual(login["entrada"].strip(), "acceso-1")
        subidas = [l["args"][1] for l in docker if l["args"][0] == "push"]
        self.assertEqual(subidas, ["%s/ticketera-%s:%s" % (REGISTRO, n, ETIQUETA) for n in NOMBRES[1:]])
        self.assertEqual(docker[-1]["args"][0], "logout")
        self.assertFalse((self.estado / "token").exists())

    # test_publicar_borra_el_token_aunque_falle_la_subida
    def test_publicar_borra_el_token_aunque_falle_la_subida(self):
        self.registro({})
        self.assertExito(self.publicar("revisar"))
        self.assertExito(self.publicar("token"))
        proceso = self.publicar("publicar", FALSO_DOCKER_FALLA="push")
        self.assertNotEqual(proceso.returncode, 0)
        self.assertFalse((self.estado / "token").exists())
        self.assertEqual(self.llamadas_de("docker")[-1]["args"][0], "logout")

    # test_publicar_exige_token para no intentar subir sin sesión
    def test_publicar_exige_token(self):
        self.registro({})
        self.assertExito(self.publicar("revisar"))
        proceso = self.publicar("publicar")
        self.assertEqual(proceso.returncode, 1)
        self.assertIn("primero va imagenes.sh token", proceso.stderr)
        self.assertEqual(self.llamadas_de("docker"), [])

    # test_valida_etiqueta_y_registro antes de llamar a nadie
    def test_valida_etiqueta_y_registro(self):
        for etiqueta in ("0123456789", "0123456789AB", "0123456789abcd", ""):
            with self.subTest(etiqueta=etiqueta):
                self.assertNotEqual(self.publicar("revisar", ETIQUETA=etiqueta).returncode, 0)
        for registro in ("ghcr.io/cuenta", "us-central1-docker.pkg.dev/proyecto",
                         "us-central1-docker.pkg.dev/proyecto/repo/extra"):
            with self.subTest(registro=registro):
                self.assertEqual(self.publicar("revisar", REGISTRO_IMAGENES=registro).returncode, 2)
        self.assertEqual(self.publicar("otro").returncode, 2)
        self.assertEqual(self.llamadas_de(), [])
