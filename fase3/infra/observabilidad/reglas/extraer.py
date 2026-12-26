# extraer convierte un PrometheusRule en el formato de archivo de reglas que leen promtool check y promtool test
# Uso: python3 extraer.py <archivo.reglas.yaml> > reglas.yaml

import sys

import yaml


# principal junta los grupos de todos los PrometheusRule del archivo y los imprime como un archivo de reglas
def principal():
    grupos = []
    for objeto in yaml.safe_load_all(open(sys.argv[1])):
        if objeto and objeto.get("kind") == "PrometheusRule":
            grupos.extend(objeto["spec"]["groups"])
    if not grupos:
        sys.exit("No hay grupos de reglas en %s" % sys.argv[1])
    yaml.safe_dump({"groups": grupos}, sys.stdout, allow_unicode=True, sort_keys=False, width=1000)


principal()
