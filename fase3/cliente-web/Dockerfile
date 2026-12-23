# Imagen del cliente web; el contexto de construcción es la carpeta fase3/cliente-web
# Los tipos de los contratos (src/gen) están versionados: aquí no hacen falta los .proto

# Pruebas y compilación. Si una prueba falla, no hay imagen
FROM node:24.24-alpine AS compilacion
WORKDIR /fuente
COPY package.json package-lock.json ./
RUN npm ci --ignore-scripts --no-audit --no-fund
COPY . .
RUN npm run probar && npm run construir

# Servidor de archivos sin root en el puerto 8080
FROM nginxinc/nginx-unprivileged:1.30.6-alpine-slim@sha256:5d8bb9437d74a600ec5dbf90c035451c724dc33eac8d3a71078f6f8612c345f6
ENV NGINX_ENVSUBST_FILTER="^TICKETERA_"
COPY nginx/sitio.conf.template /etc/nginx/templates/default.conf.template
COPY --from=compilacion /fuente/dist /usr/share/nginx/html
EXPOSE 8080
USER 101:101
