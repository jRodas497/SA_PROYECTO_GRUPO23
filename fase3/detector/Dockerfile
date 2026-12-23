# Imagen del detector; el contexto de construcción es la carpeta fase3/detector

# Compilación, pruebas y extracción del jar en capas
FROM maven:3.9-eclipse-temurin-21-noble AS compilacion
WORKDIR /fuente
# Las dependencias van en su propia capa: solo se descargan de nuevo si cambia el pom
COPY pom.xml ./
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q package \
    && java -Djarmode=tools -jar target/ticketera-detector-*.jar extract --layers --application-filename app.jar --destination /extraido

# Imagen final sin shell ni gestor de paquetes, con un usuario sin privilegios
FROM gcr.io/distroless/java21-debian12:nonroot@sha256:7e37784d94dccbf5ccb195c73b295f5ad00cd266512dfbac12eb9c3c28f8077d
WORKDIR /app
COPY --from=compilacion /extraido/dependencies/ ./
COPY --from=compilacion /extraido/spring-boot-loader/ ./
COPY --from=compilacion /extraido/snapshot-dependencies/ ./
COPY --from=compilacion /extraido/application/ ./
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError"
EXPOSE 8081
USER 65532:65532
# Sin argumentos vigila Prometheus; con capturar o calibrar hace ese trabajo y termina
ENTRYPOINT ["/usr/bin/java", "-jar", "/app/app.jar"]
