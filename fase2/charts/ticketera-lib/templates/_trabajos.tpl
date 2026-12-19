{{/*
Jobs de un solo uso con la misma imagen del servicio (por ejemplo migrar o sembrar), como hooks de Helm.
Un hook pre-install corre antes que el resto del chart: no puede usar la ServiceAccount ni el ConfigMap
<nombre>-entorno, así que usa la cuenta default sin token y recibe las variables literales en línea.
Sus pods no llevan las etiquetas de selección del servicio: un pod sin readiness entraría a los Services.
*/}}
{{- define "ticketera-lib.trabajos" -}}
{{- $raiz := . -}}
{{- $nombre := include "ticketera-lib.nombre" . -}}
{{- $seg := .Values.seguridad | default dict -}}
{{- range $clave, $t := .Values.trabajos }}
{{- if $t.habilitado }}
{{- $id := printf "%s-%s" $nombre $clave | trunc 52 | trimSuffix "-" }}
apiVersion: batch/v1
kind: Job
metadata:
  name: {{ $id }}
  labels:
    app.kubernetes.io/name: {{ $id }}
    app.kubernetes.io/instance: {{ $raiz.Release.Name }}
    app.kubernetes.io/part-of: ticketera
    app.kubernetes.io/component: {{ $raiz.Values.componente | default $nombre }}
    app.kubernetes.io/managed-by: {{ $raiz.Release.Service }}
    ticketera.io/capa: {{ $raiz.Values.capa | default "aplicacion" }}
    ticketera.io/trabajo: {{ $clave }}
  annotations:
    helm.sh/hook: {{ required (printf "trabajos.%s.hook es obligatorio" $clave) $t.hook | quote }}
    helm.sh/hook-weight: {{ $t.pesoHook | default 0 | quote }}
    # Se borra el anterior antes de crear el nuevo y el exitoso al terminar; uno fallido queda para leer su log
    helm.sh/hook-delete-policy: before-hook-creation,hook-succeeded
spec:
  # Reintentos con espera creciente (10 s, 20 s, 40 s...): cubren una base que todavía está arrancando
  backoffLimit: {{ $t.reintentos | default 5 }}
  activeDeadlineSeconds: {{ $t.plazoSegundos | default 600 }}
  template:
    metadata:
      labels:
        app.kubernetes.io/name: {{ $id }}
        app.kubernetes.io/instance: {{ $raiz.Release.Name }}
        app.kubernetes.io/part-of: ticketera
        ticketera.io/capa: {{ $raiz.Values.capa | default "aplicacion" }}
        ticketera.io/trabajo: {{ $clave }}
    spec:
      restartPolicy: Never
      automountServiceAccountToken: false
      enableServiceLinks: false
      {{- with $raiz.Values.imagen.secretosDescarga }}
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
      {{- with $raiz.Values.tolerancias }}
      tolerations:
        {{- toYaml . | nindent 8 }}
      {{- end }}
      containers:
        - name: {{ $clave }}
          image: {{ include "ticketera-lib.imagen" $raiz }}
          imagePullPolicy: {{ $raiz.Values.imagen.politica | default "IfNotPresent" }}
          {{- with $t.comando }}
          command:
            {{- toYaml . | nindent 12 }}
          {{- end }}
          args:
            {{- required (printf "trabajos.%s.argumentos es obligatorio" $clave) $t.argumentos | toYaml | nindent 12 }}
          {{- with $raiz.Values.entornoDesdeConfigMaps }}
          # ConfigMaps que existen antes del chart (plataforma-direcciones)
          envFrom:
            {{- range . }}
            - configMapRef:
                name: {{ . }}
            {{- end }}
          {{- end }}
          {{- $entorno := merge (dict) ($t.entorno | default dict) ($raiz.Values.entorno | default dict) }}
          {{- if or $entorno $raiz.Values.secretos }}
          env:
            {{- range $variable, $valor := $entorno }}
            - name: {{ $variable }}
              value: {{ $valor | toString | quote }}
            {{- end }}
            {{- range $raiz.Values.secretos }}
            - name: {{ .variable }}
              valueFrom:
                secretKeyRef:
                  name: {{ .secreto }}
                  key: {{ .clave }}
            {{- end }}
          {{- end }}
          resources:
            {{- $t.recursos | default $raiz.Values.recursos | toYaml | nindent 12 }}
          securityContext:
            allowPrivilegeEscalation: false
            readOnlyRootFilesystem: {{ ternary false true (eq (toString $seg.raizSoloLectura) "false") }}
            capabilities:
              drop: ["ALL"]
          volumeMounts:
            {{- range $raiz.Values.volumenesTemporales }}
            - name: tmp-{{ . | trimPrefix "/" | replace "/" "-" }}
              mountPath: {{ . }}
            {{- end }}
      volumes:
        {{- range $raiz.Values.volumenesTemporales }}
        - name: tmp-{{ . | trimPrefix "/" | replace "/" "-" }}
          emptyDir:
            sizeLimit: 256Mi
        {{- end }}
---
{{- end }}
{{- end }}
{{- end -}}
