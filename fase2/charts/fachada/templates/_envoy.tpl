{{/* Configuración de Envoy: un listener gRPC con una ruta por método y un listener que solo expone /ready y las métricas */}}
{{- define "fachada.envoy" -}}
{{- $destinos := .Values.destinos -}}
{{- $usados := dict -}}
{{- if hasKey $destinos "rechazar" -}}
{{- fail "destinos.rechazar está reservado: es el destino que pausa un método" -}}
{{- end -}}
{{- range $clave, $r := .Values.rutas -}}
{{- if ne $r.destino "rechazar" -}}
{{- if not (hasKey $destinos $r.destino) -}}
{{- fail (printf "rutas.%s.destino=%q no está en destinos ni es rechazar" $clave $r.destino) -}}
{{- end -}}
{{- $_ := set $usados $r.destino true -}}
{{- end -}}
{{- end -}}
{{- $pausa := .Values.pausa -}}
{{- $vs := .Values.verificacionSalud -}}
{{- $lim := .Values.limites -}}
{{- $at := .Values.deteccionAtipicos -}}
# Administración solo en localhost: /quitquitquit y similares no quedan expuestos en la red del clúster
admin:
  address:
    socket_address: { address: 127.0.0.1, port_value: 9901 }

# Límite global de conexiones entrantes: protege al proceso de Envoy en una avalancha
overload_manager:
  resource_monitors:
    - name: envoy.resource_monitors.global_downstream_max_connections
      typed_config:
        "@type": type.googleapis.com/envoy.extensions.resource_monitors.downstream_connections.v3.DownstreamConnectionsConfig
        max_active_downstream_connections: {{ $lim.maxConexionesEntrantes }}

static_resources:
  listeners:
    # Entrada gRPC de los clientes (HTTP/2 sin TLS dentro del clúster y por NodePort)
    - name: entrada_grpc
      address:
        socket_address: { address: 0.0.0.0, port_value: {{ .Values.puertos.grpc }} }
      per_connection_buffer_limit_bytes: 32768
      filter_chains:
        - filters:
            - name: envoy.filters.network.http_connection_manager
              typed_config:
                "@type": type.googleapis.com/envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager
                stat_prefix: entrada
                codec_type: AUTO
                http2_protocol_options:
                  max_concurrent_streams: 100
                common_http_protocol_options:
                  idle_timeout: 300s
                # Registro por llamada sin cabeceras de autorización: método, destino, código y duración
                access_log:
                  - name: envoy.access_loggers.stdout
                    typed_config:
                      "@type": type.googleapis.com/envoy.extensions.access_loggers.stream.v3.StdoutAccessLog
                      log_format:
                        json_format:
                          inicio: "%START_TIME%"
                          metodo: "%REQ(:PATH)%"
                          destino: "%UPSTREAM_CLUSTER%"
                          host: "%UPSTREAM_HOST%"
                          http: "%RESPONSE_CODE%"
                          grpcStatus: "%GRPC_STATUS(NUMBER)%"
                          banderas: "%RESPONSE_FLAGS%"
                          duracionMs: "%DURATION%"
                          correlationId: "%REQ(X-CORRELATION-ID)%"
                route_config:
                  name: rutas_por_metodo
                  virtual_hosts:
                    - name: ticketera
                      domains: ["*"]
                      routes:
                        {{- range $clave, $r := .Values.rutas }}
                        # {{ $clave }}
                        {{- if eq $r.destino "rechazar" }}
                        # En pausa (por ejemplo durante un corte de datos): Envoy responde solo, sin llamar a ningún
                        # servicio, con UNAVAILABLE en una respuesta gRPC de solo cabeceras; el cliente puede reintentar
                        - match:
                            path: {{ $r.metodo | quote }}
                            {{- include "fachada.soloGrpc" . | nindent 28 }}
                          direct_response:
                            status: 200
                          response_headers_to_add:
                            - header: { key: content-type, value: application/grpc }
                              append_action: OVERWRITE_IF_EXISTS_OR_ADD
                            - header: { key: grpc-status, value: "14" }
                              append_action: OVERWRITE_IF_EXISTS_OR_ADD
                            - header: { key: grpc-message, value: {{ $pausa.mensaje | quote }} }
                              append_action: OVERWRITE_IF_EXISTS_OR_ADD
                            - header: { key: x-ticketera-destino, value: rechazar }
                              append_action: OVERWRITE_IF_EXISTS_OR_ADD
                        {{- else }}
                        - match:
                            path: {{ $r.metodo | quote }}
                            {{- include "fachada.soloGrpc" . | nindent 28 }}
                          route:
                            cluster: {{ $r.destino }}
                            timeout: {{ $r.plazo }}
                            # Respeta el deadline del cliente sin pasar del plazo de la ruta
                            max_stream_duration:
                              grpc_timeout_header_max: {{ $r.plazo }}
                          response_headers_to_add:
                            - header: { key: x-ticketera-destino, value: {{ $r.destino }} }
                              append_action: OVERWRITE_IF_EXISTS_OR_ADD
                        {{- end }}
                        {{- end }}
                      # Un método sin ruta (por ejemplo PagosService) no llega a ningún servicio: el cliente recibe UNIMPLEMENTED
                http_filters:
                  # El navegador no puede leer los trailers de HTTP/2: habla gRPC-Web y este filtro lo traduce a gRPC hacia
                  # los servicios (fase 3, ADR-021). Una llamada gRPC normal pasa sin cambios
                  - name: envoy.filters.http.grpc_web
                    typed_config:
                      "@type": type.googleapis.com/envoy.extensions.filters.http.grpc_web.v3.GrpcWeb
                  - name: envoy.filters.http.router
                    typed_config:
                      "@type": type.googleapis.com/envoy.extensions.filters.http.router.v3.Router

    # Sondas de Kubernetes y métricas para Prometheus; reenvía solo dos rutas de la administración local
    - name: metricas
      address:
        socket_address: { address: 0.0.0.0, port_value: {{ .Values.puertos.metricas }} }
      filter_chains:
        - filters:
            - name: envoy.filters.network.http_connection_manager
              typed_config:
                "@type": type.googleapis.com/envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager
                stat_prefix: metricas
                codec_type: AUTO
                route_config:
                  name: administracion
                  virtual_hosts:
                    - name: administracion
                      domains: ["*"]
                      routes:
                        - match: { path: /ready }
                          route: { cluster: administracion_local }
                        - match: { path: /stats/prometheus }
                          route: { cluster: administracion_local }
                        - match: { prefix: / }
                          direct_response: { status: 404 }
                http_filters:
                  - name: envoy.filters.http.router
                    typed_config:
                      "@type": type.googleapis.com/envoy.extensions.filters.http.router.v3.Router

  clusters:
    - name: administracion_local
      type: STATIC
      connect_timeout: 1s
      load_assignment:
        cluster_name: administracion_local
        endpoints:
          - lb_endpoints:
              - endpoint:
                  address:
                    socket_address: { address: 127.0.0.1, port_value: 9901 }
    {{- range $nombre, $_ := $usados }}
    {{- $d := index $destinos $nombre }}
    # {{ $nombre }}: el Service headless devuelve una IP por pod listo y Envoy reparte cada llamada entre ellas
    - name: {{ $nombre }}
      type: STRICT_DNS
      dns_lookup_family: V4_ONLY
      dns_refresh_rate: 5s
      respect_dns_ttl: false
      lb_policy: ROUND_ROBIN
      connect_timeout: 1s
      typed_extension_protocol_options:
        envoy.extensions.upstreams.http.v3.HttpProtocolOptions:
          "@type": type.googleapis.com/envoy.extensions.upstreams.http.v3.HttpProtocolOptions
          explicit_http_config:
            http2_protocol_options: {}
      load_assignment:
        cluster_name: {{ $nombre }}
        endpoints:
          - lb_endpoints:
              - endpoint:
                  address:
                    socket_address: { address: {{ $d.direccion }}, port_value: {{ $d.puerto }} }
      # Backpressure: lo que pase de estos límites se rechaza al instante con UNAVAILABLE en vez de encolarse sin fin
      circuit_breakers:
        thresholds:
          - priority: DEFAULT
            max_connections: {{ $lim.maxConexiones }}
            max_pending_requests: {{ $lim.maxPendientes }}
            max_requests: {{ $lim.maxPeticiones }}
            max_retries: {{ $lim.maxReintentos }}
      # Un pod que encadena errores sale del reparto por un tiempo, sin esperar a su readiness
      outlier_detection:
        consecutive_5xx: {{ $at.errores5xxConsecutivos }}
        consecutive_gateway_failure: {{ $at.errores5xxConsecutivos }}
        interval: 5s
        base_ejection_time: {{ $at.expulsion }}
        max_ejection_percent: {{ $at.maxPorcentaje }}
      {{- if $vs.habilitada }}
      health_checks:
        - timeout: {{ $vs.tiempoLimite }}
          interval: {{ $vs.intervalo }}
          unhealthy_threshold: {{ $vs.fallas }}
          healthy_threshold: {{ $vs.exitos }}
          grpc_health_check:
            service_name: {{ $d.servicioSalud | quote }}
      {{- end }}
    {{- end }}
{{- end -}}

{{/*
Condición de ruta para llamadas gRPC (application/grpc) y gRPC-Web (application/grpc-web+proto). No se usa "grpc: {}"
porque Envoy elige la ruta antes de que el filtro grpc_web traduzca la petición, y esa condición no acepta gRPC-Web
*/}}
{{- define "fachada.soloGrpc" -}}
headers:
  - name: content-type
    string_match: { prefix: application/grpc }
{{- end -}}
