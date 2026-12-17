# Imagen del monolito; el contexto de construcción es la carpeta fase1

# Compilación de todos los módulos con el wrapper de Maven y extracción del jar en capas
FROM eclipse-temurin:21-jdk AS compilacion
WORKDIR /fuente
COPY . .
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q -DskipTests package \
    && java -Djarmode=tools -jar monolito/target/monolito-*.jar extract --layers --application-filename app.jar --destination /extraido

# Compilación estática de la sonda de salud gRPC
FROM golang:1.27.5-alpine AS sonda
RUN CGO_ENABLED=0 go install -trimpath -ldflags="-s -w" github.com/grpc-ecosystem/grpc-health-probe@v0.4.64

# Imagen final sin shell ni gestor de paquetes, con un usuario sin privilegios
FROM gcr.io/distroless/java21-debian12:nonroot@sha256:7e37784d94dccbf5ccb195c73b295f5ad00cd266512dfbac12eb9c3c28f8077d
ARG VERSION=0.1.0
LABEL org.opencontainers.image.title="ticketera-monolito" \
      org.opencontainers.image.version="${VERSION}"
WORKDIR /app
COPY --from=sonda /go/bin/grpc-health-probe /bin/grpc_health_probe
# Capas de la que menos cambia a la que más cambia
COPY --from=compilacion /extraido/dependencies/ ./
COPY --from=compilacion /extraido/spring-boot-loader/ ./
COPY --from=compilacion /extraido/snapshot-dependencies/ ./
COPY --from=compilacion /extraido/application/ ./
# Memoria máxima relativa al límite del contenedor y salida inmediata si se agota
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError"
EXPOSE 9090 8081
USER 65532:65532
ENTRYPOINT ["/usr/bin/java", "-jar", "/app/app.jar"]
