# sumar_cpu suma los requests de CPU de los manifiestos renderizados y falla si pasan del límite
# Uso: python3 sumar_cpu.py <límite en m> <nodos> <workers> <manifiesto.yaml>...

import sys

import yaml


# milicores convierte un valor de CPU de Kubernetes (100m, 0.1, 1) a milicores
def milicores(valor):
    texto = str(valor)
    if texto.endswith("m"):
        return float(texto[:-1])
    return float(texto) * 1000


# recargador busca en los argumentos del operador el request de CPU que pone a cada config-reloader
def recargador(objetos):
    for objeto in objetos:
        for contenedor in contenedores(objeto, "0m"):
            for argumento in contenedor.get("args", []):
                if argumento.startswith("--config-reloader-cpu-request="):
                    return argumento.split("=", 1)[1]
    return "0m"


# contenedores devuelve los contenedores e initContainers del pod de un objeto, o una lista vacía; a Prometheus y
# Alertmanager les suma el config-reloader que les agrega el operador
def contenedores(objeto, cpu_recargador):
    plantilla = objeto.get("spec", {})
    if objeto.get("kind") in ("Deployment", "StatefulSet", "DaemonSet", "Job"):
        plantilla = plantilla.get("template", {}).get("spec", {})
    elif objeto.get("kind") in ("Prometheus", "Alertmanager"):
        return [{"name": objeto["kind"].lower(), "resources": plantilla.get("resources", {})},
                {"name": "config-reloader", "resources": {"requests": {"cpu": cpu_recargador}}}]
    else:
        return []
    return plantilla.get("containers", []) + plantilla.get("initContainers", [])


# veces devuelve cuántos pods corren de un objeto: réplicas, o un DaemonSet por nodo donde puede ir
def veces(objeto, nodos, workers):
    if objeto.get("kind") == "DaemonSet":
        tolerancias = objeto["spec"]["template"]["spec"].get("tolerations") or []
        return nodos if any(t.get("operator") == "Exists" and not t.get("key") for t in tolerancias) else workers
    if objeto.get("kind") == "Job":
        return 0
    return objeto.get("spec", {}).get("replicas", 1) or 0


# principal imprime cada objeto con su aporte y el total
def principal():
    limite, nodos, workers = float(sys.argv[1]), int(sys.argv[2]), int(sys.argv[3])
    total = 0.0
    objetos = [o for archivo in sys.argv[4:] for o in yaml.safe_load_all(open(archivo)) if o]
    cpu_recargador = recargador(objetos)
    for objeto in objetos:
        n = veces(objeto, nodos, workers)
        suma = sum(milicores(c.get("resources", {}).get("requests", {}).get("cpu", 0))
                   for c in contenedores(objeto, cpu_recargador))
        if suma and n:
            print("%6.0fm  %s/%s × %d" % (suma * n, objeto["kind"], objeto["metadata"]["name"], n))
            total += suma * n
    print("%6.0fm  total" % total)
    if total > limite:
        print("Se pasa del límite de %.0fm" % limite)
        sys.exit(1)


principal()
