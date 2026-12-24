# extraer_configmap imprime una clave de un ConfigMap de un manifiesto renderizado
# Uso: python3 extraer_configmap.py <manifiesto.yaml> <clave>

import sys

import yaml


# principal busca la clave en los ConfigMap del archivo y falla si no la encuentra
def principal():
    for objeto in yaml.safe_load_all(open(sys.argv[1])):
        if objeto and objeto.get("kind") == "ConfigMap" and sys.argv[2] in objeto.get("data", {}):
            sys.stdout.write(objeto["data"][sys.argv[2]])
            return
    sys.exit("No hay un ConfigMap con la clave %s" % sys.argv[2])


principal()
