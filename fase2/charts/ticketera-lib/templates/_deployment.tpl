{{/* Deployment del servicio con sondas, recursos, antiafinidad preferida y contexto de seguridad sin root */}}
{{- define "ticketera-lib.deployment" -}}
{{- $nombre := include "ticketera-lib.nombre" . -}}
{{- $p := .Values.puertos -}}
{{- $s := .Values.salud -}}
{{- $sondaTipo := $s.tipo | default "grpc" -}}
{{- $seg := .Values.seguridad | default dict -}}
{{- $c := .Values.contenedor | default dict -}}
{{- $t := .Values.terminacion | default dict -}}
apiVersion: apps/v1
kind: Deployment
metadata:
  name: {{ $nombre }}
  labels:
    {{- include "ticketera-lib.etiquetas" . | nindent 4 }}
spec:
  {{- if not .Values.autoescalado.habilitado }}
  # replicas: 0 es válido (servicio instalado sin réplicas antes de su corte); solo un valor ausente toma 2
  replicas: {{ ternary 2 .Values.replicas (kindIs "invalid" .Values.replicas) }}
  {{- end }}
  revisionHistoryLimit: 5
  # Un pod nuevo debe estar listo antes de retirar uno viejo: nunca baja la capacidad en un despliegue
  strategy:
    type: RollingUpdate
    rollingUpdate:
      maxUnavailable: 0
      maxSurge: 1
  {{- with .Values.segundosListo }}
  # Tiempo que un pod nuevo debe llevar listo antes de retirar uno viejo
  minReadySeconds: {{ . }}
  {{- end }}
  # Un despliegue que no progresa en este tiempo queda marcado como fallido (helm --wait lo detecta)
  progressDeadlineSeconds: {{ .Values.plazoDespliegue | default 600 }}
  selector:
    matchLabels:
      {{- include "ticketera-lib.selector" . | nindent 6 }}
  template:
    metadata:
      labels:
        {{- include "ticketera-lib.etiquetas" . | nindent 8 }}
        {{- with .Values.etiquetasPod }}
        {{- toYaml . | nindent 8 }}
        {{- end }}
      annotations:
        # Reinicia los pods cuando cambia cualquier valor del release (entorno, rutas de la fachada, recursos)
        ticketera.io/configuracion: {{ toJson .Values | sha256sum | trunc 16 }}
        {{- with .Values.anotacionesPod }}
        {{- toYaml . | nindent 8 }}
        {{- end }}
    spec:
      serviceAccountName: {{ $nombre }}
      automountServiceAccountToken: false
      enableServiceLinks: false
      terminationGracePeriodSeconds: {{ $t.gracia | default 30 }}
      {{- with .Values.imagen.secretosDescarga }}
      imagePullSecrets:
        {{- range . }}
        - name: {{ . }}
        {{- end }}
      {{- end }}
      securityContext:
        runAsNonRoot: true
        runAsUser: {{ $seg.usuario | default 65532 }}
        runAsGroup: {{ $seg.usuario | default 65532 }}
        fsGroup: {{ $seg.usuario | default 65532 }}
        seccompProfile:
          type: RuntimeDefault
      # Réplicas en nodos distintos cuando se puede; si solo queda un worker, conviven en él
      affinity:
        podAntiAffinity:
          {{- if eq (.Values.antiafinidad | default "preferida") "requerida" }}
          requiredDuringSchedulingIgnoredDuringExecution:
            - topologyKey: kubernetes.io/hostname
              labelSelector:
                matchLabels:
                  {{- include "ticketera-lib.selector" . | nindent 18 }}
          {{- else }}
          preferredDuringSchedulingIgnoredDuringExecution:
            - weight: 100
              podAffinityTerm:
                topologyKey: kubernetes.io/hostname
                labelSelector:
                  matchLabels:
                    {{- include "ticketera-lib.selector" . | nindent 20 }}
          {{- end }}
        {{- with .Values.afinidadNodo }}
        nodeAffinity:
          {{- toYaml . | nindent 10 }}
        {{- end }}
      topologySpreadConstraints:
        - maxSkew: 1
          topologyKey: kubernetes.io/hostname
          whenUnsatisfiable: ScheduleAnyway
          labelSelector:
            matchLabels:
              {{- include "ticketera-lib.selector" . | nindent 14 }}
      {{- with .Values.tolerancias }}
      tolerations:
        {{- toYaml . | nindent 8 }}
      {{- end }}
      containers:
        - name: {{ $nombre }}
          image: {{ include "ticketera-lib.imagen" . }}
          imagePullPolicy: {{ .Values.imagen.politica | default "IfNotPresent" }}
          {{- with $c.comando }}
          command:
            {{- toYaml . | nindent 12 }}
          {{- end }}
          {{- with $c.argumentos }}
          args:
            {{- toYaml . | nindent 12 }}
          {{- end }}
          ports:
            - name: grpc
              containerPort: {{ $p.grpc }}
              protocol: TCP
            {{- range .Values.puertosAdicionales }}
            - name: {{ .nombre }}
              containerPort: {{ .puerto }}
              protocol: TCP
            {{- end }}
            {{- if .Values.metricas.habilitadas }}
            - name: metricas
              containerPort: {{ $p.metricas }}
              protocol: TCP
            {{- end }}
          {{- if or .Values.entornoDesdeConfigMaps .Values.entorno }}
          envFrom:
            {{- range .Values.entornoDesdeConfigMaps }}
            - configMapRef:
                name: {{ . }}
            {{- end }}
            {{- if .Values.entorno }}
            - configMapRef:
                name: {{ $nombre }}-entorno
            {{- end }}
          {{- end }}
          {{- if .Values.secretos }}
          env:
            {{- range .Values.secretos }}
            - name: {{ .variable }}
              valueFrom:
                secretKeyRef:
                  name: {{ .secreto }}
                  key: {{ .clave }}
            {{- end }}
          {{- end }}
          # Arranque: el mismo chequeo de vida, con margen para la JVM o las migraciones
          startupProbe:
            {{- if eq $sondaTipo "http" }}
            {{- include "ticketera-lib.sondaHttp" (dict "ruta" $s.rutaLiveness "puerto" $s.puertoHttp) | nindent 12 }}
            {{- else }}
            {{- include "ticketera-lib.sondaGrpc" (dict "puerto" $p.grpc "servicio" $s.servicioLiveness) | nindent 12 }}
            {{- end }}
            periodSeconds: {{ $s.startup.periodo }}
            failureThreshold: {{ $s.startup.fallas }}
            timeoutSeconds: {{ $s.startup.timeout | default 2 }}
          # Vida: solo dice que el proceso responde; nunca depende de la base, Kafka ni Redis
          livenessProbe:
            {{- if eq $sondaTipo "http" }}
            {{- include "ticketera-lib.sondaHttp" (dict "ruta" $s.rutaLiveness "puerto" $s.puertoHttp) | nindent 12 }}
            {{- else }}
            {{- include "ticketera-lib.sondaGrpc" (dict "puerto" $p.grpc "servicio" $s.servicioLiveness) | nindent 12 }}
            {{- end }}
            periodSeconds: {{ $s.liveness.periodo }}
            failureThreshold: {{ $s.liveness.fallas }}
            timeoutSeconds: {{ $s.liveness.timeout | default 2 }}
          # Disponibilidad: exige la base del servicio; si falla, el pod sale de los endpoints sin reiniciarse
          readinessProbe:
            {{- if eq $sondaTipo "http" }}
            {{- include "ticketera-lib.sondaHttp" (dict "ruta" $s.rutaReadiness "puerto" $s.puertoHttp) | nindent 12 }}
            {{- else }}
            {{- include "ticketera-lib.sondaGrpc" (dict "puerto" $p.grpc "servicio" $s.servicioReadiness) | nindent 12 }}
            {{- end }}
            periodSeconds: {{ $s.readiness.periodo }}
            failureThreshold: {{ $s.readiness.fallas }}
            timeoutSeconds: {{ $s.readiness.timeout | default 2 }}
          # Espera a que los endpoints y la fachada dejen de enviar tráfico antes de recibir SIGTERM
          lifecycle:
            preStop:
              sleep:
                seconds: {{ $t.preStopSegundos | default 5 }}
          resources:
            {{- required "recursos es obligatorio (requests y limits)" .Values.recursos | toYaml | nindent 12 }}
          securityContext:
            allowPrivilegeEscalation: false
            readOnlyRootFilesystem: {{ ternary false true (eq (toString $seg.raizSoloLectura) "false") }}
            capabilities:
              drop: ["ALL"]
          volumeMounts:
            {{- range .Values.volumenesTemporales }}
            - name: tmp-{{ . | trimPrefix "/" | replace "/" "-" }}
              mountPath: {{ . }}
            {{- end }}
            {{- range .Values.volumenesConfigMap }}
            - name: {{ .nombre }}
              mountPath: {{ .ruta }}
              readOnly: true
            {{- end }}
      volumes:
        {{- range .Values.volumenesTemporales }}
        - name: tmp-{{ . | trimPrefix "/" | replace "/" "-" }}
          emptyDir:
            sizeLimit: 256Mi
        {{- end }}
        {{- range .Values.volumenesConfigMap }}
        - name: {{ .nombre }}
          configMap:
            name: {{ .configMap }}
        {{- end }}
---
{{- end -}}
