# Imagen del servicio de Pagos; el contexto de construcción es la carpeta fase2, igual que en Inventario

# Compilación del binario estático
FROM golang:1.26.11-bookworm@sha256:ea47ee45f1284d60f9cc09cb2c3bb4f508c256b640bd8bb30342ff13d1adcb52 AS compilacion
WORKDIR /fuente
# Las dependencias van en su propia capa: solo se descargan de nuevo si cambian go.mod o go.sum
COPY servicios/pagos/go.mod servicios/pagos/go.sum ./
RUN --mount=type=cache,target=/go/pkg/mod go mod download
COPY servicios/pagos/ ./
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /pagos ./cmd/pagos

# Imagen final sin shell ni gestor de paquetes, con un usuario sin privilegios
FROM gcr.io/distroless/static-debian12:nonroot@sha256:afa5c872c891853ca7fcf1f12c3edb23f7eeef36189728842dd51042ff57f7ab
COPY --from=compilacion /pagos /pagos
# Puerto gRPC y puerto HTTP de métricas
EXPOSE 9090 8081
USER 65532:65532
ENTRYPOINT ["/pagos"]
