{{/* Nombre del servicio: es también el nombre del Service y del DNS interno */}}
{{- define "ticketera-lib.nombre" -}}
{{- required "nombre es obligatorio" .Values.nombre | trunc 50 | trimSuffix "-" -}}
{{- end -}}

{{/* Etiquetas de selección; no cambian entre versiones para que el Deployment siga siendo el mismo */}}
{{- define "ticketera-lib.selector" -}}
app.kubernetes.io/name: {{ include "ticketera-lib.nombre" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{/* Etiquetas comunes de todos los recursos */}}
{{- define "ticketera-lib.etiquetas" -}}
{{ include "ticketera-lib.selector" . }}
app.kubernetes.io/part-of: ticketera
app.kubernetes.io/component: {{ .Values.componente | default (include "ticketera-lib.nombre" .) }}
app.kubernetes.io/version: {{ .Values.imagen.tag | default .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" }}
ticketera.io/capa: {{ .Values.capa | default "aplicacion" }}
{{- end -}}

{{/* Imagen completa; exige el tag para no desplegar nunca una imagen sin versión */}}
{{- define "ticketera-lib.imagen" -}}
{{- $i := .Values.imagen -}}
{{- $tag := required "imagen.tag es obligatorio: el SHA del commit (helm ... --set imagen.tag=<sha12>)" $i.tag -}}
{{- if $i.registro -}}
{{ printf "%s/%s:%s" $i.registro $i.repositorio $tag }}
{{- else -}}
{{ printf "%s:%s" $i.repositorio $tag }}
{{- end -}}
{{- end -}}

{{/* Sonda gRPC con el servicio de salud indicado; un servicio vacío pregunta por el servidor completo */}}
{{- define "ticketera-lib.sondaGrpc" -}}
grpc:
  port: {{ .puerto }}
  service: {{ .servicio | quote }}
{{- end -}}

{{/* Sonda HTTP, para componentes que no hablan gRPC en su salud (Envoy) */}}
{{- define "ticketera-lib.sondaHttp" -}}
httpGet:
  path: {{ .ruta }}
  port: {{ .puerto }}
{{- end -}}

{{/* Todos los recursos del servicio, en el orden en que conviene leerlos */}}
{{- define "ticketera-lib.todo" -}}
{{ include "ticketera-lib.serviceaccount" . }}
{{ include "ticketera-lib.configmap" . }}
{{ include "ticketera-lib.deployment" . }}
{{ include "ticketera-lib.service" . }}
{{ include "ticketera-lib.pdb" . }}
{{ include "ticketera-lib.hpa" . }}
{{ include "ticketera-lib.servicemonitor" . }}
{{ include "ticketera-lib.networkpolicy" . }}
{{ include "ticketera-lib.trabajos" . }}
{{- end -}}
