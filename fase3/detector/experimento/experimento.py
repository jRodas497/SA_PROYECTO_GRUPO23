#!/usr/bin/env python3
"""Experimento local del detector: Pagos real, su PostgreSQL, Prometheus y carga constante, con fallas inyectadas.

  experimento.py capturar --salida datos/local.json   baseline y episodios para calibrar (unos 70 minutos)
  experimento.py en-vivo --salida <carpeta>           el detector corriendo de verdad y la alerta de Prometheus (unos 40)

Las fallas entran como en el clúster: un despliegue progresivo de Pagos con PAGOS_LATENCIA o PAGOS_FALLAS_PORCENTAJE. El
contenedor nuevo arranca antes de retirar el viejo, así que hay también episodios de control: el mismo despliegue sin falla.
Solo usa contenedores, red y puertos propios (rcf-*), y los borra al terminar. Lo que mide es de esta máquina, no de GCP.

Necesita Docker y tres imágenes: ticketera-pagos:local, ticketera-detector:local y las públicas que se listan abajo.
"""

import argparse
import json
import subprocess
import sys
import time
import urllib.parse
import urllib.request
from pathlib import Path

AQUI = Path(__file__).resolve().parent
FASE2 = AQUI.parents[2] / "fase2"
RED = "rcf-red"
PAGOS, DETECTOR = "ticketera-pagos:local", "ticketera-detector:local"
POSTGRES, PROMETHEUS, K6 = "postgres:18.7-alpine", "prom/prometheus:v3.9.1", "grafana/k6:2.4.0"
PASO, SLO_SEGUNDOS, SLO_OBJETIVO = 5, "0.5", 0.99

# (nombre, conjunto, variables de Pagos). «prueba» se reserva: no influye en los parámetros elegidos
EPISODIOS = [
    ("latencia de 100 ms", "calibracion", {"PAGOS_LATENCIA": "100ms"}),
    ("5 % de fallas", "calibracion", {"PAGOS_FALLAS_PORCENTAJE": "5"}),
    ("latencia de 400 ms", "calibracion", {"PAGOS_LATENCIA": "400ms"}),
    ("latencia de 200 ms", "prueba", {"PAGOS_LATENCIA": "200ms"}),
    ("10 % de fallas", "prueba", {"PAGOS_FALLAS_PORCENTAJE": "10"}),
    ("despliegue sin falla", "prueba", {}),
    ("latencia de 700 ms", "prueba", {"PAGOS_LATENCIA": "700ms"}),
]
# Un despliegue es algo normal: si el bosque no ve ninguno al entrenar, los toma por anomalías (ADR-022)
ENTRE_DESPLIEGUES = 240
EN_VIVO = [
    ("latencia de 250 ms", {"PAGOS_LATENCIA": "250ms"}),
    ("despliegue sin falla", {}),
    ("12 % de fallas", {"PAGOS_FALLAS_PORCENTAJE": "12"}),
    ("otro despliegue sin falla", {}),
    ("latencia de 600 ms", {"PAGOS_LATENCIA": "600ms"}),
    ("40 % de fallas", {"PAGOS_FALLAS_PORCENTAJE": "40"}),
]


def docker(*argumentos, revisar=True):
    if argumentos[:2] == ("run", "-d"):
        # Si al equipo le falta memoria, que Linux cierre el experimento y no los programas de quien lo corre
        argumentos = ("run", "-d", "--oom-score-adj", "900", "--memory", "400m", *argumentos[2:])
    p = subprocess.run(["docker", *argumentos], capture_output=True, text=True)
    if revisar and p.returncode:
        sys.exit(f"docker {argumentos[0]} falló: {p.stderr.strip()}")
    return p.stdout.strip()


def direccion(contenedor):
    return docker("inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", contenedor)


def esperar(que, url, segundos=60):
    limite = time.time() + segundos
    while time.time() < limite:
        try:
            with urllib.request.urlopen(url, timeout=2) as r:
                if r.status == 200:
                    return
        except OSError:
            pass
        time.sleep(0.5)
    sys.exit(f"{que} no respondió en {segundos} s")


class Laboratorio:
    """Levanta y retira los contenedores. Los procesadores se reparten para que la carga no compita con lo que mide."""

    def __init__(self):
        self.pagos = 0

    def __enter__(self):
        self.limpiar()
        docker("network", "create", RED)
        # En memoria: el disco de un portátil mete pausas que no tienen que ver con la prueba
        docker("run", "-d", "--name", "rcf-postgres", "--network", RED, "--network-alias", "postgres", "--cpuset-cpus", "0",
               "--tmpfs", "/var/lib/postgresql", "-e", "POSTGRES_USER=pagos", "-e", "POSTGRES_PASSWORD=pagos",
               "-e", "POSTGRES_DB=pagos", POSTGRES)
        docker("run", "-d", "--name", "rcf-prometheus", "--network", RED, "--cpuset-cpus", "3",
               "-v", f"{AQUI}/prometheus.yml:/etc/prometheus/prometheus.yml:ro",
               "-v", f"{AQUI}/reglas.yml:/etc/prometheus/reglas.yml:ro", PROMETHEUS)
        self.prometheus = f"http://{direccion('rcf-prometheus')}:9090"
        esperar("Prometheus", self.prometheus + "/-/ready")
        self.desplegar({})
        return self

    def __exit__(self, *_):
        self.limpiar()

    def limpiar(self):
        nombres = docker("ps", "-aq", "--filter", "name=^rcf-").split()
        if nombres:
            docker("rm", "-f", "-v", *nombres)
        docker("network", "rm", RED, revisar=False)

    def cargar(self, minutos, semilla):
        docker("run", "-d", "--name", "rcf-k6", "--network", RED, "--cpuset-cpus", "2", "-e", f"MINUTOS={minutos}",
               "-e", f"SEMILLA={semilla}", "-v", f"{AQUI}/carga.k6.js:/carga.js:ro", "-v", f"{FASE2}/proto:/proto:ro",
               K6, "run", "--quiet", "/carga.js")

    def desplegar(self, variables):
        """Como un Deployment con maxSurge 1 y maxUnavailable 0. Kafka no existe aquí: los eventos esperan en la Outbox."""
        inicio = int(time.time())
        anterior, self.pagos = self.pagos, self.pagos + 1
        entorno = {"POSTGRES_HOST": "postgres", "POSTGRES_BASE": "pagos", "POSTGRES_USUARIO": "pagos",
                   "POSTGRES_CONTRASENA": "pagos", "TICKETERA_EVENTOS_INTERVALO": "1h", **variables}
        docker("run", "-d", "--name", f"rcf-pagos-{self.pagos}", "--network", RED, "--network-alias", "pagos",
               "--cpuset-cpus", "1", *[a for k, v in entorno.items() for a in ("-e", f"{k}={v}")], PAGOS)
        esperar("Pagos", f"http://{direccion(f'rcf-pagos-{self.pagos}')}:8081/metrics")
        time.sleep(3)  # la migración y la primera consulta de salud
        if anterior:
            docker("stop", "-t", "20", f"rcf-pagos-{anterior}")
        return inicio

    def episodio(self, variables, duracion):
        inicio = self.desplegar(variables)
        dormir_hasta(inicio + duracion)
        self.desplegar({})
        return inicio, int(time.time())

    def rango(self, consulta, inicio, fin):
        datos = urllib.parse.urlencode({"query": consulta, "start": inicio, "end": fin, "step": PASO}).encode()
        with urllib.request.urlopen(self.prometheus + "/api/v1/query_range", datos, timeout=30) as r:
            return json.load(r)["data"]["result"]


def dormir_hasta(momento):
    time.sleep(max(0, momento - time.time()))


def avisar(texto):
    print(time.strftime("%H:%M:%S"), texto, flush=True)


def capturar(o):
    salida = Path(o.salida).resolve()
    salida.parent.mkdir(parents=True, exist_ok=True)
    minutos = 2 + o.entrenamiento + o.validacion + len(EPISODIOS) * (o.falla + o.recuperacion + 30) // 60 + 6
    with Laboratorio() as lab:
        lab.cargar(minutos, 23)
        avisar(f"carga en marcha; termina en menos de {minutos} minutos")
        inicio = int(time.time()) + 120  # la primera ventana de rate()
        medio = inicio + o.entrenamiento * 60
        fin = medio + o.validacion * 60
        plan = {"origen": "local", "descripcion": "Servicio de Pagos real en un solo equipo, con PostgreSQL y Prometheus reales, "
                "carga de k6 y fallas inyectadas con PAGOS_LATENCIA y PAGOS_FALLAS_PORCENTAJE. Lo normal incluye un despliegue sin "
                "cambios cada 4 minutos. No es evidencia de producción: "
                "en GCP hay que calibrar otra vez.",
                "paso": PASO, "sloSegundos": SLO_SEGUNDOS, "sloObjetivo": SLO_OBJETIVO,
                "entrenamiento": {"inicio": inicio, "fin": medio - PASO}, "validacion": {"inicio": medio, "fin": fin},
                "episodios": [], "lecturas": {}}
        # El primero, a los dos minutos; el último deja lugar para que la ventana de rate() se recupere antes del corte
        for momento in range(inicio + 120, fin - 150, ENTRE_DESPLIEGUES):
            dormir_hasta(momento)
            avisar("despliegue normal")
            lab.desplegar({})
        dormir_hasta(fin)
        for nombre, conjunto, variables in EPISODIOS:
            avisar(nombre)
            desde, hasta = lab.episodio(variables, o.falla)
            plan["episodios"].append({"nombre": nombre, "objetivo": "pagos", "conjunto": conjunto, "falla": bool(variables),
                                      "inicio": desde, "fin": hasta})
            dormir_hasta(hasta + o.recuperacion)
        ruta = salida.with_suffix(".plan.json")
        ruta.write_text(json.dumps(plan, ensure_ascii=False, indent=2))
        docker("run", "--rm", "--network", RED, "--user", "0", "-v", f"{salida.parent}:/datos", DETECTOR, "capturar",
               f"--plan=/datos/{ruta.name}", "--prometheus=http://rcf-prometheus:9090", f"--salida=/datos/{salida.name}")
        ruta.unlink()
        avisar(f"datos en {salida}")


def en_vivo(o):
    salida = Path(o.salida).resolve()
    salida.mkdir(parents=True, exist_ok=True)
    with Laboratorio() as lab:
        lab.cargar(4 + o.normal + len(EN_VIVO) * (o.falla + o.recuperacion + 30) // 60 + 3, o.semilla)
        docker("run", "-d", "--name", "rcf-detector", "--network", RED, "--network-alias", "detector", "--cpuset-cpus", "3",
               "--read-only", "--tmpfs", "/tmp", "-e", "DETECTOR_PROMETHEUS=http://rcf-prometheus:9090",
               "-e", "DETECTOR_SERVICIOS=pagos", DETECTOR)
        comienzo = int(time.time()) + 90
        dormir_hasta(comienzo + o.normal * 60)
        episodios = []
        for nombre, variables in EN_VIVO:
            avisar(nombre)
            episodios.append((nombre, bool(variables), *lab.episodio(variables, o.falla)))
            dormir_hasta(episodios[-1][3] + o.recuperacion)
        fin = int(time.time())
        series = {
            "puntaje": 'ticketera_anomalia_puntaje{objetivo="pagos"}',
            "umbral": 'ticketera_anomalia_umbral{objetivo="pagos"}',
            "alerta": 'ALERTS{alertname="AnomaliaDetectada",alertstate="firing"}',
            "p95": 'histogram_quantile(0.95, sum by (le) (rate(grpc_server_handling_seconds_bucket{grpc_service=~"ticketera.*"}[1m])))',
            "errores": '(sum(rate(grpc_server_handled_total{grpc_service=~"ticketera.*",grpc_code=~"Internal|Unknown|Unavailable|'
                       'DeadlineExceeded|DataLoss|ResourceExhausted"}[1m])) or vector(0)) / '
                       'sum(rate(grpc_server_handled_total{grpc_service=~"ticketera.*"}[1m]))',
            "lentas": f'1 - sum(rate(grpc_server_handling_seconds_bucket{{grpc_service=~"ticketera.*",le="{SLO_SEGUNDOS}"}}[1m])) / '
                      'sum(rate(grpc_server_handling_seconds_count{grpc_service=~"ticketera.*"}[1m]))',
            "trafico": 'sum(rate(grpc_server_handled_total{grpc_service=~"ticketera.*"}[1m]))',
        }
        medido = {}
        for nombre, consulta in series.items():
            resultado = lab.rango(consulta, comienzo, fin)
            medido[nombre] = {int(t): float(v) for t, v in resultado[0]["values"]} if resultado else {}
        (salida / "detector.log").write_text(docker("logs", "rcf-detector"))
    (salida / "series.json").write_text(json.dumps({"episodios": episodios, "series": medido}))
    texto = informe_en_vivo(episodios, medido, comienzo)
    (salida / "informe.md").write_text(texto)
    print(texto)


def informe_en_vivo(episodios, s, comienzo):
    """Tiempos desde la inyección hasta el puntaje, la alerta y el SLO, leídos de Prometheus."""
    normal = [t for t in s["trafico"] if comienzo <= t < episodios[0][2]]
    presupuesto = (1 - SLO_OBJETIVO) * 3600 * sum(s["trafico"][t] for t in normal) / len(normal)
    filas = ["# Detector en vivo: inyección, alerta y SLO", "",
             f"Medido en un solo equipo, no en GCP. SLO provisional: {SLO_OBJETIVO:.0%} de las llamadas correctas y en menos de "
             f"{SLO_SEGUNDOS} s. Segundos desde la inyección, con resolución de {PASO} s.", "",
             "| Episodio | Puntaje sobre el umbral | Alerta activa en Prometheus | SLI fuera del objetivo | Se agota el presupuesto de 1 h |"
             " p95 máximo | Errores máximos |", "|---|---|---|---|---|---|---|"]
    for nombre, falla, desde, hasta in episodios:
        tiempos = [t for t in sorted(s["trafico"]) if desde <= t <= hasta]
        gastado, agotado, sli = 0.0, None, None
        for t in tiempos:
            malas = min(1, max(0, s["errores"].get(t, 0)) + max(0, s["lentas"].get(t, 0)))
            gastado += malas * s["trafico"][t] * PASO
            sli = sli or (t if malas > 1 - SLO_OBJETIVO else None)
            agotado = agotado or (t if gastado > presupuesto else None)
        puntaje = next((t for t in tiempos if s["puntaje"].get(t, 0) > s["umbral"].get(t, 9e9)), None)
        alerta = next((t for t in tiempos if t in s["alerta"]), None)
        cuando = [f"{t - desde} s" if t else "no" for t in (puntaje, alerta, sli, agotado)]
        # Si la racha que disparó la alerta empezó antes de la falla, la alerta no la detectó: coincidió con ella
        racha = alerta
        while racha and s["puntaje"].get(racha - PASO, 0) > s["umbral"].get(racha - PASO, 9e9):
            racha -= PASO
        if racha and racha < desde:
            cuando[1] += " (la condición venía de antes: no cuenta)"
        filas.append(f"| {nombre} | {' | '.join(cuando)} | {max(s['p95'].get(t, 0) for t in tiempos) * 1000:.0f} ms | "
                     f"{max(s['errores'].get(t, 0) for t in tiempos):.1%} |")
    falsas = sum(1 for t in s["alerta"] if t - PASO not in s["alerta"]
                 and not any(f and d <= t <= h + 120 for _, f, d, h in episodios))
    return "\n".join([*filas, "", f"Alertas fuera de una falla (falsas): {falsas}.", ""])


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ordenes = p.add_subparsers(dest="orden", required=True)
    c = ordenes.add_parser("capturar")
    c.add_argument("--entrenamiento", type=int, default=25, help="minutos normales para construir el bosque")
    c.add_argument("--validacion", type=int, default=14, help="minutos normales para fijar el umbral")
    v = ordenes.add_parser("en-vivo")
    v.add_argument("--normal", type=int, default=5, help="minutos normales antes de la primera falla")
    v.add_argument("--semilla", type=int, default=101, help="de la carga; distinta de la que se usó para calibrar")
    for orden in (c, v):
        orden.add_argument("--salida", required=True)
        orden.add_argument("--falla", type=int, default=100 if orden is c else 180, help="segundos que dura cada falla")
        orden.add_argument("--recuperacion", type=int, default=130, help="segundos entre episodios")
    o = p.parse_args()
    (capturar if o.orden == "capturar" else en_vivo)(o)


if __name__ == "__main__":
    main()
