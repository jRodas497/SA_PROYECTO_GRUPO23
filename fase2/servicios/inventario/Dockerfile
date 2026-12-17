# Imagen del servicio de Inventario; el contexto de construcción es la carpeta fase2

# Compilación del servicio y de sus módulos, y extracción del jar en capas
FROM eclipse-temurin:21.0.13.1_2-jdk-noble AS compilacion
WORKDIR /fuente
COPY . .
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q -DskipTests -pl servicios/inventario -am package \
    && java -Djarmode=tools -jar servicios/inventario/target/ticketera-inventario-*.jar extract --layers --application-filename app.jar --destination /extraido

# Imagen final sin shell ni gestor de paquetes, con un usuario sin privilegios
FROM gcr.io/distroless/java21-debian12:nonroot@sha256:7e37784d94dccbf5ccb195c73b295f5ad00cd266512dfbac12eb9c3c28f8077d
WORKDIR /app
# Capas ordenadas de la que menos cambia a la que más cambia
COPY --from=compilacion /extraido/dependencies/ ./
COPY --from=compilacion /extraido/spring-boot-loader/ ./
COPY --from=compilacion /extraido/snapshot-dependencies/ ./
COPY --from=compilacion /extraido/application/ ./
# Memoria máxima relativa al límite del contenedor y salida inmediata si se agota
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError"
# Puertos gRPC público e interno y puerto HTTP de métricas
EXPOSE 9090 9091 8081
USER 65532:65532
# Arranque sin argumentos fijos, para que quien ejecute la imagen agregue migrar o sembrar
ENTRYPOINT ["/usr/bin/java", "-jar", "/app/app.jar"]
