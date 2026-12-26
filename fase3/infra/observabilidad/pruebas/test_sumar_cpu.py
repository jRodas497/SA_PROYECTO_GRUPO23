# test_sumar_cpu prueba la suma de requests de CPU con manifiestos pequeños escritos en la prueba

import pathlib
import shutil
import subprocess
import tempfile
import unittest

# SCRIPT es el programa que suma los requests
SCRIPT = pathlib.Path(__file__).resolve().parent / "sumar_cpu.py"

# MANIFIESTOS cubren réplicas, DaemonSet con y sin tolerancia general, Job, el operador y Prometheus
MANIFIESTOS = """
apiVersion: apps/v1
kind: Deployment
metadata: {name: dos-replicas}
spec:
  replicas: 2
  template:
    spec:
      containers:
        - {name: a, resources: {requests: {cpu: 10m}}}
      initContainers:
        - {name: b, resources: {requests: {cpu: "0.005"}}}
---
apiVersion: apps/v1
kind: DaemonSet
metadata: {name: en-todos}
spec:
  template:
    spec:
      tolerations: [{operator: Exists}]
      containers:
        - {name: a, resources: {requests: {cpu: 10m}}}
---
apiVersion: apps/v1
kind: DaemonSet
metadata: {name: solo-workers}
spec:
  template:
    spec:
      tolerations: [{key: otra, operator: Exists}]
      containers:
        - {name: a, resources: {requests: {cpu: 5m}}}
---
apiVersion: batch/v1
kind: Job
metadata: {name: de-una-vez}
spec:
  template:
    spec:
      containers:
        - {name: a, resources: {requests: {cpu: 500m}}}
---
apiVersion: apps/v1
kind: Deployment
metadata: {name: operador}
spec:
  template:
    spec:
      containers:
        - name: a
          args: [--config-reloader-cpu-request=5m]
          resources: {requests: {cpu: 20m}}
---
apiVersion: monitoring.coreos.com/v1
kind: Prometheus
metadata: {name: prometheus}
spec:
  resources: {requests: {cpu: 100m}}
"""


# PruebasSumarCpu revisa el total y el corte por límite
class PruebasSumarCpu(unittest.TestCase):

    # setUp escribe los manifiestos de prueba
    def setUp(self):
        self.tmp = pathlib.Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.archivo = self.tmp / "m.yaml"
        self.archivo.write_text(MANIFIESTOS)

    # sumar corre el script con el límite dado, 4 nodos y 3 workers
    def sumar(self, limite):
        return subprocess.run(["python3", "-I", str(SCRIPT), str(limite), "4", "3", str(self.archivo)],
                              capture_output=True, text=True, timeout=30)

    # test_cuenta_replicas_nodos_y_recargador como los programa Kubernetes
    def test_cuenta_replicas_nodos_y_recargador(self):
        proceso = self.sumar(500)
        self.assertEqual(proceso.returncode, 0, proceso.stderr)
        self.assertIn("30m  Deployment/dos-replicas × 2", proceso.stdout)
        self.assertIn("40m  DaemonSet/en-todos × 4", proceso.stdout)
        self.assertIn("15m  DaemonSet/solo-workers × 3", proceso.stdout)
        self.assertIn("105m  Prometheus/prometheus × 1", proceso.stdout)
        self.assertNotIn("de-una-vez", proceso.stdout)
        self.assertIn("210m  total", proceso.stdout)

    # test_falla_si_se_pasa_del_limite y lo dice
    def test_falla_si_se_pasa_del_limite(self):
        proceso = self.sumar(200)
        self.assertEqual(proceso.returncode, 1)
        self.assertIn("Se pasa del límite de 200m", proceso.stdout)


if __name__ == "__main__":
    unittest.main()
