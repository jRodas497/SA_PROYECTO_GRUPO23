#!/usr/bin/env bash
# Validación estática de la infraestructura de Plataforma (T17-T24), sin clúster:
#   1. helm lint y helm template de los charts, y casos que deben fallar (sin tag, HPA con mínimo 1)
#   2. reglas del enunciado sobre lo renderizado: réplicas, sondas gRPC, requests/limits, PDB, antiafinidad, HPA, no root
#   3. kubeconform estricto contra Kubernetes 1.36 y los CRD reales de Strimzi 1.4.0
#   4. la configuración renderizada de Envoy con el propio binario (--mode validate)
#   5. shellcheck de los scripts
# Uso: pruebas/plataforma/validar_manifiestos.sh   Requiere Docker, kubectl (para kustomize), python3 con PyYAML y red.
# Códigos de salida: 0 pasa, 1 falla, 2 no se puede ejecutar.
set -uo pipefail

FASE=$(cd "$(dirname "$0")/../.." && pwd)
IMAGEN_HELM=${IMAGEN_HELM:-alpine/helm:4.3.3}
IMAGEN_KUBECONFORM=${IMAGEN_KUBECONFORM:-ghcr.io/yannh/kubeconform:v0.8.0}
IMAGEN_ENVOY=${IMAGEN_ENVOY:-envoyproxy/envoy:distroless-v1.40.2}
IMAGEN_SHELLCHECK=${IMAGEN_SHELLCHECK:-koalaman/shellcheck:stable}
STRIMZI=${VERSION_STRIMZI:-1.4.0}
CORRIDA="manifiestos-$(date -u +%Y%m%dT%H%M%SZ)"
EVIDENCIA=${EVIDENCIA:-$FASE/docs/evidencias/plataforma/$CORRIDA.txt}
TRABAJO=$(mktemp -d)
FALLAS=0

command -v docker >/dev/null || { echo "NO SE PUEDE EJECUTAR: falta docker" >&2; exit 2; }
command -v kubectl >/dev/null || { echo "NO SE PUEDE EJECUTAR: falta kubectl (kustomize)" >&2; exit 2; }
python3 -c "import yaml" 2>/dev/null || { echo "NO SE PUEDE EJECUTAR: falta PyYAML" >&2; exit 2; }
mkdir -p "$(dirname "$EVIDENCIA")"
exec > >(tee "$EVIDENCIA") 2>&1
trap 'rm -rf "$TRABAJO"' EXIT

helm() {
    docker run --rm -u "$(id -u):$(id -g)" -e HELM_CACHE_HOME=/tmp/c -e HELM_CONFIG_HOME=/tmp/c -e HELM_DATA_HOME=/tmp/c \
        -v "$FASE/charts:/charts" -w /charts "$IMAGEN_HELM" "$@"
}
esperar() {
    if [ "$2" = "$3" ]; then echo "PASA  $1"; else echo "FALLA $1: obtenido '$2', esperado '$3'"; FALLAS=$((FALLAS + 1)); fi
}
resultado() { if "$@" >"$TRABAJO/ultima.txt" 2>&1; then echo ok; else echo error; fi; }

echo "Validación de manifiestos $CORRIDA"
echo "Commit: $(git -C "$FASE" rev-parse --short=12 HEAD 2>/dev/null || echo desconocido) (más cambios sin commit, si los hay)"
echo "Herramientas: $IMAGEN_HELM, $IMAGEN_KUBECONFORM, $IMAGEN_ENVOY, $IMAGEN_SHELLCHECK, $(kubectl version --client 2>/dev/null | head -1)"
echo

echo "== 1. Charts"
mkdir -p "$TRABAJO/render"
for c in monolito inventario pagos fachada; do
    helm dependency build "$c" >/dev/null 2>&1
    esperar "helm lint $c" "$(resultado helm lint "$c" --strict --set imagen.tag=0123456789ab)" "ok"
    helm template "$c" "$c" -n "$([ "$c" = fachada ] && echo plataforma || echo aplicacion)" \
        --set imagen.tag=0123456789ab --api-versions monitoring.coreos.com/v1 > "$TRABAJO/render/$c.yaml"
done
esperar "Sin imagen.tag el chart se niega a renderizar" "$(resultado helm template monolito monolito)" "error"
grep -q "imagen.tag es obligatorio" "$TRABAJO/ultima.txt" && echo "      mensaje: $(grep -o 'imagen.tag es obligatorio[^)]*)' "$TRABAJO/ultima.txt")"
esperar "Un HPA con mínimo 1 se rechaza" \
    "$(resultado helm template pagos pagos --set imagen.tag=x --set autoescalado.minimo=1)" "error"
esperar "Una ruta hacia un destino inexistente se rechaza" \
    "$(resultado helm template fachada fachada --set rutas.crearOrden.destino=pagos)" "error"
esperar "Sin la API de Prometheus no se crea ServiceMonitor" \
    "$(helm template pagos pagos --set imagen.tag=x | grep -c '^kind: ServiceMonitor')" "0"

echo
echo "== 2. Reglas del enunciado sobre lo renderizado"
python3 - "$TRABAJO/render" <<'PYEOF'
import sys, glob, yaml, os
fallas = 0
def comprobar(nombre, cond, detalle=""):
    global fallas
    print(("PASA  " if cond else "FALLA ") + nombre + ("" if cond else f": {detalle}"))
    if not cond:
        fallas += 1
for archivo in sorted(glob.glob(os.path.join(sys.argv[1], "*.yaml"))):
    docs = [d for d in yaml.safe_load_all(open(archivo)) if d]
    por_tipo = {}
    for d in docs:
        por_tipo.setdefault(d["kind"], []).append(d)
    for dep in por_tipo.get("Deployment", []):
        n = dep["metadata"]["name"]
        spec = dep["spec"]; pod = spec["template"]["spec"]; c = pod["containers"][0]
        hpa = [h for h in por_tipo.get("HorizontalPodAutoscaler", []) if h["spec"]["scaleTargetRef"]["name"] == n]
        replicas = hpa[0]["spec"]["minReplicas"] if hpa else spec.get("replicas", 1)
        comprobar(f"{n}: al menos 2 réplicas (HPA o replicas)", replicas >= 2, replicas)
        comprobar(f"{n}: HPA con mínimo 2 y métrica de CPU", bool(hpa) and hpa[0]["spec"]["minReplicas"] >= 2
                  and hpa[0]["spec"]["metrics"][0]["resource"]["name"] == "cpu")
        for sonda in ("startupProbe", "livenessProbe", "readinessProbe"):
            comprobar(f"{n}: {sonda}", sonda in c)
        if n != "fachada":
            comprobar(f"{n}: sondas gRPC", all("grpc" in c[s] for s in ("startupProbe", "livenessProbe", "readinessProbe")))
            comprobar(f"{n}: readiness y liveness usan servicios de salud distintos",
                      c["readinessProbe"]["grpc"]["service"] != c["livenessProbe"]["grpc"]["service"])
        r = c.get("resources", {})
        comprobar(f"{n}: requests y limits de CPU y memoria",
                  all(k in r.get(t, {}) for t in ("requests", "limits") for k in ("cpu", "memory")))
        comprobar(f"{n}: antiafinidad entre réplicas", "podAntiAffinity" in pod.get("affinity", {}))
        comprobar(f"{n}: la antiafinidad no impide reprogramar al drenar (preferida)",
                  "preferredDuringSchedulingIgnoredDuringExecution" in pod["affinity"]["podAntiAffinity"])
        comprobar(f"{n}: sin root", pod["securityContext"].get("runAsNonRoot") is True and pod["securityContext"].get("runAsUser", 0) != 0)
        sc = c.get("securityContext", {})
        comprobar(f"{n}: sin escalada, sin capacidades, raíz de solo lectura",
                  sc.get("allowPrivilegeEscalation") is False and sc.get("capabilities", {}).get("drop") == ["ALL"]
                  and sc.get("readOnlyRootFilesystem") is True)
        comprobar(f"{n}: el despliegue nunca baja la capacidad (maxUnavailable 0)",
                  spec["strategy"]["rollingUpdate"]["maxUnavailable"] == 0)
        pdb = [p for p in por_tipo.get("PodDisruptionBudget", []) if p["metadata"]["name"] == n]
        comprobar(f"{n}: PodDisruptionBudget con minAvailable 1", bool(pdb) and pdb[0]["spec"].get("minAvailable") == 1)
        imagen = c["image"]
        comprobar(f"{n}: imagen con tag explícito y no latest", ":" in imagen and not imagen.endswith(":latest"), imagen)
        comprobar(f"{n}: sin credenciales en texto plano (solo secretKeyRef)",
                  all("valueFrom" in e for e in c.get("env", [])))
    svcs = [s["metadata"]["name"] for s in por_tipo.get("Service", [])]
    base = os.path.basename(archivo)[:-5]
    comprobar(f"{base}: Service y Service headless", base in svcs and f"{base}-pods" in svcs, svcs)
sys.exit(1 if fallas else 0)
PYEOF
[ $? -eq 0 ] || FALLAS=$((FALLAS + 1))

echo
echo "== 3. kubeconform (Kubernetes 1.36 y CRD de Strimzi $STRIMZI)"
mkdir -p "$TRABAJO/crd" "$TRABAJO/esquemas"
for f in 040-Crd-kafka.yaml 043-Crd-kafkatopic.yaml 045-Crd-kafkanodepool.yaml; do
    curl -fsSL -o "$TRABAJO/crd/$f" \
        "https://raw.githubusercontent.com/strimzi/strimzi-kafka-operator/$STRIMZI/packaging/install/cluster-operator/$f" \
        || { echo "FALLA no se pudo descargar el CRD $f"; FALLAS=$((FALLAS + 1)); }
done
python3 - "$TRABAJO/crd" "$TRABAJO/esquemas" <<'PYEOF'
import sys, glob, json, os, yaml
def estricto(n):
    if isinstance(n, dict):
        if n.get("type") == "object" and "properties" in n and not n.get("x-kubernetes-preserve-unknown-fields") \
                and "additionalProperties" not in n:
            n["additionalProperties"] = False
        for v in n.values(): estricto(v)
    elif isinstance(n, list):
        for v in n: estricto(v)
for f in glob.glob(os.path.join(sys.argv[1], "*.yaml")):
    crd = yaml.safe_load(open(f))
    for v in crd["spec"]["versions"]:
        s = v["schema"]["openAPIV3Schema"]; estricto(s)
        s["properties"].update({"apiVersion": {"type": "string"}, "kind": {"type": "string"}, "metadata": {"type": "object"}})
        json.dump(s, open(os.path.join(sys.argv[2], f"{crd['spec']['names']['kind'].lower()}_{v['name']}.json"), "w"))
PYEOF
kubectl kustomize "$FASE/infra/datos" > "$TRABAJO/render/datos-kustomize.yaml"
cp "$FASE"/infra/k8s/*.yaml "$FASE"/infra/strimzi/*.yaml "$FASE"/infra/plataforma/*.yaml \
   "$FASE"/infra/observabilidad/podmonitor-kafka.yaml "$TRABAJO/render/"
docker run --rm -v "$TRABAJO:/t" "$IMAGEN_KUBECONFORM" -strict -summary -output text -kubernetes-version 1.36.0 \
    -schema-location default \
    -schema-location '/t/esquemas/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json' \
    -schema-location 'https://raw.githubusercontent.com/datreeio/CRDs-catalog/main/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json' \
    /t/render > "$TRABAJO/kubeconform.txt" 2>&1
codigo=$?
sed 's/^/      /' "$TRABAJO/kubeconform.txt"
esperar "kubeconform estricto de charts e infra" "$codigo" "0"
esperar "Ningún recurso omitido por falta de esquema" "$(grep -o 'Skipped: [0-9]*' "$TRABAJO/kubeconform.txt")" "Skipped: 0"

echo
echo "== 4. Envoy valida la configuración renderizada de la fachada"
python3 -c '
import sys, yaml
for d in yaml.safe_load_all(open(sys.argv[1])):
    if d and d["kind"] == "ConfigMap" and d["metadata"]["name"] == "fachada-envoy":
        open(sys.argv[2], "w").write(d["data"]["envoy.yaml"])
' "$TRABAJO/render/fachada.yaml" "$TRABAJO/envoy.yaml"
esperar "envoy --mode validate" "$(resultado docker run --rm -v "$TRABAJO/envoy.yaml:/etc/envoy/envoy.yaml:ro" \
    "$IMAGEN_ENVOY" --mode validate --config-path /etc/envoy/envoy.yaml)" "ok"
tail -1 "$TRABAJO/ultima.txt" | sed 's/^/      /'

echo
echo "== 5. shellcheck"
mapfile -t scripts < <(cd "$FASE" && ls infra/kubeadm/*.sh infra/*.sh infra/secretos/*.sh infra/k8s/*.sh infra/strimzi/*.sh \
    infra/plataforma/*.sh infra/observabilidad/*.sh infra/datos/postgres/*.sh infra/datos/postgres/corte/*.sh \
    pruebas/plataforma/*.sh pruebas/drain/*.sh)
docker run --rm -v "$FASE:/f" -w /f "$IMAGEN_SHELLCHECK" -x -S warning "${scripts[@]}" > "$TRABAJO/shellcheck.txt" 2>&1
codigo=$?
[ -s "$TRABAJO/shellcheck.txt" ] && sed 's/^/      /' "$TRABAJO/shellcheck.txt"
esperar "shellcheck sin avisos ni errores en ${#scripts[@]} scripts" "$codigo" "0"

echo
echo "== 6. Otros"
esperar "El parche JSON de local-path es JSON válido con YAML válido dentro" "$(python3 - "$FASE/infra/kubeadm/03-complementos.sh" <<'PYEOF'
import json, re, sys, yaml
texto = open(sys.argv[1]).read()
m = re.search(r"patch configmap local-path-config --type merge \\\n\s+-p '(\{.*\})'", texto)
d = json.loads(m.group(1))
pod = yaml.safe_load(d["data"]["helperPod.yaml"])
print("ok" if any(t["key"] == "node-role.kubernetes.io/control-plane" for t in pod["spec"]["tolerations"]) else "error")
PYEOF
)" "ok"
esperar "Los KafkaTopic son exactamente los tópicos de la Fase 1" \
    "$(python3 -c '
import sys, yaml
f1 = sorted(l.split("#")[0].strip() for l in open(sys.argv[1]) if l.split("#")[0].strip())
k8s = sorted(d["metadata"]["name"] for d in yaml.safe_load_all(open(sys.argv[2])) if d)
print("ok" if f1 == k8s else f"{f1} != {k8s}")' "$FASE/infra/kafka/topicos.txt" "$FASE/infra/strimzi/topicos.yaml")" "ok"
esperar "No hay secretos en los archivos de Plataforma (sin data: en Secrets versionados)" \
    "$(grep -rlE '^kind: Secret' "$FASE/infra" "$FASE/charts" 2>/dev/null | wc -l)" "0"

echo
if [ "$FALLAS" -eq 0 ]; then echo "RESULTADO: PASA"; echo "Evidencia: ${EVIDENCIA#"$FASE"/}"; exit 0; fi
echo "RESULTADO: FALLA ($FALLAS comprobaciones)"
exit 1
