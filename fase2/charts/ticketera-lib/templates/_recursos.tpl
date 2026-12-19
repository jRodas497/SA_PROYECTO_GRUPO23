{{/* ServiceAccount propia, sin token montado: los servicios no hablan con la API de Kubernetes */}}
{{- define "ticketera-lib.serviceaccount" -}}
apiVersion: v1
kind: ServiceAccount
metadata:
  name: {{ include "ticketera-lib.nombre" . }}
  labels:
    {{- include "ticketera-lib.etiquetas" . | nindent 4 }}
automountServiceAccountToken: false
---
{{- end -}}

{{/* Variables literales del release; las direcciones de la plataforma vienen de plataforma-direcciones */}}
{{- define "ticketera-lib.configmap" -}}
{{- if .Values.entorno }}
apiVersion: v1
kind: ConfigMap
metadata:
  name: {{ include "ticketera-lib.nombre" . }}-entorno
  labels:
    {{- include "ticketera-lib.etiquetas" . | nindent 4 }}
data:
  {{- range $clave, $valor := .Values.entorno }}
  {{ $clave }}: {{ $valor | toString | quote }}
  {{- end }}
---
{{- end }}
{{- end -}}

{{/* Service ClusterIP para el tráfico normal y Service headless para el balanceo por llamada de gRPC */}}
{{- define "ticketera-lib.service" -}}
{{- $nombre := include "ticketera-lib.nombre" . -}}
{{- $p := .Values.puertos -}}
{{- $svc := .Values.servicio | default dict -}}
apiVersion: v1
kind: Service
metadata:
  name: {{ $nombre }}
  labels:
    {{- include "ticketera-lib.etiquetas" . | nindent 4 }}
spec:
  type: {{ $svc.tipo | default "ClusterIP" }}
  selector:
    {{- include "ticketera-lib.selector" . | nindent 4 }}
  ports:
    - name: grpc
      port: {{ $svc.puerto | default $p.grpc }}
      targetPort: grpc
      protocol: TCP
      appProtocol: kubernetes.io/h2c
      {{- if and (eq ($svc.tipo | default "ClusterIP") "NodePort") $svc.nodePort }}
      nodePort: {{ $svc.nodePort }}
      {{- end }}
    {{- range .Values.puertosAdicionales }}
    - name: {{ .nombre }}
      port: {{ .puerto }}
      targetPort: {{ .nombre }}
      protocol: TCP
      appProtocol: {{ .appProtocol | default "kubernetes.io/h2c" }}
    {{- end }}
    {{- if .Values.metricas.habilitadas }}
    - name: metricas
      port: {{ $p.metricas }}
      targetPort: metricas
      protocol: TCP
    {{- end }}
---
# Headless: el DNS devuelve la IP de cada pod listo, para que el cliente gRPC reparta llamadas entre réplicas
apiVersion: v1
kind: Service
metadata:
  name: {{ $nombre }}-pods
  labels:
    {{- include "ticketera-lib.etiquetas" . | nindent 4 }}
    ticketera.io/headless: "si"
spec:
  clusterIP: None
  publishNotReadyAddresses: false
  selector:
    {{- include "ticketera-lib.selector" . | nindent 4 }}
  ports:
    - name: grpc
      port: {{ $p.grpc }}
      targetPort: grpc
      protocol: TCP
      appProtocol: kubernetes.io/h2c
    {{- range .Values.puertosAdicionales }}
    - name: {{ .nombre }}
      port: {{ .puerto }}
      targetPort: {{ .nombre }}
      protocol: TCP
      appProtocol: {{ .appProtocol | default "kubernetes.io/h2c" }}
    {{- end }}
---
{{- end -}}

{{/* PodDisruptionBudget: un drain nunca deja al servicio sin réplicas listas */}}
{{- define "ticketera-lib.pdb" -}}
{{- if .Values.pdb.habilitado }}
apiVersion: policy/v1
kind: PodDisruptionBudget
metadata:
  name: {{ include "ticketera-lib.nombre" . }}
  labels:
    {{- include "ticketera-lib.etiquetas" . | nindent 4 }}
spec:
  minAvailable: {{ .Values.pdb.minDisponibles | default 1 }}
  # Un pod que no está listo se puede desalojar aunque el presupuesto esté agotado; evita drains bloqueados
  unhealthyPodEvictionPolicy: AlwaysAllow
  selector:
    matchLabels:
      {{- include "ticketera-lib.selector" . | nindent 6 }}
---
{{- end }}
{{- end -}}

{{/* HPA por CPU respecto del request; sube rápido en la venta flash y baja despacio */}}
{{- define "ticketera-lib.hpa" -}}
{{- $a := .Values.autoescalado -}}
{{- if $a.habilitado }}
{{- if lt (int $a.minimo) 2 }}{{ fail "autoescalado.minimo debe ser al menos 2" }}{{ end }}
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  name: {{ include "ticketera-lib.nombre" . }}
  labels:
    {{- include "ticketera-lib.etiquetas" . | nindent 4 }}
spec:
  scaleTargetRef:
    apiVersion: apps/v1
    kind: Deployment
    name: {{ include "ticketera-lib.nombre" . }}
  minReplicas: {{ $a.minimo }}
  maxReplicas: {{ $a.maximo }}
  metrics:
    - type: Resource
      resource:
        name: cpu
        target:
          type: Utilization
          averageUtilization: {{ $a.cpuObjetivo }}
  behavior:
    scaleUp:
      stabilizationWindowSeconds: 0
      selectPolicy: Max
      policies:
        - type: Percent
          value: 100
          periodSeconds: 15
        - type: Pods
          value: 2
          periodSeconds: 15
    scaleDown:
      stabilizationWindowSeconds: {{ $a.esperaBajada | default 180 }}
      policies:
        - type: Pods
          value: 1
          periodSeconds: 60
---
{{- end }}
{{- end -}}

{{/* ServiceMonitor; solo si el clúster tiene el operador de Prometheus. Agrega la etiqueta servicio */}}
{{- define "ticketera-lib.servicemonitor" -}}
{{- if and .Values.metricas.habilitadas .Values.metricas.serviceMonitor (.Capabilities.APIVersions.Has "monitoring.coreos.com/v1") }}
apiVersion: monitoring.coreos.com/v1
kind: ServiceMonitor
metadata:
  name: {{ include "ticketera-lib.nombre" . }}
  labels:
    {{- include "ticketera-lib.etiquetas" . | nindent 4 }}
spec:
  selector:
    matchLabels:
      {{- include "ticketera-lib.selector" . | nindent 6 }}
    matchExpressions:
      # Solo el Service ClusterIP; el headless apuntaría a los mismos pods dos veces
      - key: ticketera.io/headless
        operator: DoesNotExist
  endpoints:
    - port: metricas
      path: {{ .Values.metricas.ruta }}
      interval: {{ .Values.metricas.intervalo | default "15s" }}
      scrapeTimeout: {{ .Values.metricas.tiempoLimite | default "10s" }}
      relabelings:
        - sourceLabels: [__meta_kubernetes_pod_label_app_kubernetes_io_name]
          targetLabel: servicio
        - sourceLabels: [__meta_kubernetes_pod_node_name]
          targetLabel: nodo
---
{{- end }}
{{- end -}}

{{/* NetworkPolicy opcional: solo los orígenes listados llegan al puerto gRPC y a cada puerto adicional; observabilidad llega a métricas */}}
{{- define "ticketera-lib.networkpolicy" -}}
{{- $np := .Values.politicaRed | default dict -}}
{{- if $np.habilitada }}
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: {{ include "ticketera-lib.nombre" . }}
  labels:
    {{- include "ticketera-lib.etiquetas" . | nindent 4 }}
spec:
  podSelector:
    matchLabels:
      {{- include "ticketera-lib.selector" . | nindent 6 }}
  policyTypes: ["Ingress"]
  ingress:
    - ports:
        - port: grpc
          protocol: TCP
      from:
        {{- required "politicaRed.permitirDesde no puede estar vacío" $np.permitirDesde | toYaml | nindent 8 }}
    {{- range .Values.puertosAdicionales }}
    # {{ .nombre }}: sus propios orígenes; un puerto interno no hereda los del puerto público
    - ports:
        - port: {{ .nombre }}
          protocol: TCP
      from:
        {{- required (printf "puertosAdicionales[%s].permitirDesde no puede estar vacío con politicaRed habilitada" .nombre) .permitirDesde | toYaml | nindent 8 }}
    {{- end }}
    {{- if .Values.metricas.habilitadas }}
    - ports:
        - port: metricas
          protocol: TCP
      from:
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: observabilidad
    {{- end }}
---
{{- end }}
{{- end -}}
