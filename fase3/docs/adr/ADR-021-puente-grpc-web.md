# ADR-021: gRPC-Web en la fachada Envoy para el cliente del navegador

- **Estado:** propuesto por Aplicación (T17, T19). Falta la revisión de Plataforma, dueña de la fachada y del borde.
- **Fecha:** 2026-12-22
- **Relacionado:** ADR-011 (fachada por método), [`borde/README.md`](../../infra/borde/README.md), [`aplicacion.md`](../aplicacion.md).

## Contexto

El cliente web tiene que comprar y validar boletos con los servicios de la Fase 2, que solo hablan gRPC. Un navegador no puede: JavaScript no controla los marcos de HTTP/2 ni lee los trailers, y ahí viaja el resultado de cada llamada (`grpc-status`). Hace falta un traductor en el camino.

No hay streaming en los contratos: todas las llamadas son una petición y una respuesta.

## Alternativas

| | **gRPC-Web en Envoy** | JSON en Envoy (`grpc_json_transcoder`) | Backend propio para el cliente (BFF) |
|---|---|---|---|
| Contratos | Los mismos `.proto`; el cliente se genera de ellos | Hay que anotar cada `rpc` con `google.api.http` y publicar un descriptor con cada cambio | Un segundo contrato, en REST |
| Errores | `ErrorInfo.reason` llega igual que a un cliente gRPC | Se convierten a HTTP y el detalle depende de la configuración | Los traduce nuestro código |
| Ruteo por método y rollback (ADR-011) | Igual: la ruta es `/paquete.Servicio/Metodo` | Igual | Se pierde o se duplica |
| Componentes nuevos | Ninguno: un filtro | Ninguno, más el descriptor | Un servicio que desplegar, vigilar y asegurar |
| Se puede leer en las herramientas del navegador | No, es binario | Sí | Sí |

## Decisión

**El filtro `envoy.filters.http.grpc_web` en la fachada que ya existe**, con el cliente generado desde `fase2/proto` por Connect (`@connectrpc/connect-web`).

- **Mismo host para la página y para la API** (`ticketera.<dominio>`). Traefik manda `/ticketera.v1.*Service` a Envoy y el resto al cliente web. Como el origen es el mismo, no hay CORS que configurar.
- **Mismo puerto y mismas rutas** para gRPC y gRPC-Web. Los clientes de la Fase 2 no cambian.
- **Las rutas ya no se eligen con `grpc: {}`, sino por el prefijo `application/grpc` del `content-type`.** Envoy escoge la ruta antes de que el filtro traduzca, y en ese momento la petición todavía es `application/grpc-web+proto`: con `grpc: {}` respondía 404. Se comprobó con el Envoy real.
- **La autenticación sigue en cada servicio.** El navegador manda el mismo `authorization: Bearer` que cualquier cliente.

## Consecuencias

- **Positivas:** una sola definición de cada método; el corte y el rollback por método sirven también para el navegador; ningún servicio nuevo.
- **Negativas:** las llamadas no se leen a simple vista en el navegador; sin streaming del cliente al servidor (hoy no se usa); el cliente consulta la orden cada pocos segundos hasta que la Saga termina.
- **Si hiciera falta JSON** para un tercero, el filtro de transcodificación se puede agregar en la misma fachada sin quitar este.

## Verificación

- [`probar_fachada.sh`](../../../fase2/pruebas/plataforma/probar_fachada.sh), sección 6: gRPC-Web por HTTP/1.1 llega a su destino con las rutas del chart real, y las pruebas de gRPC de la Fase 2 siguen pasando ([salida](../evidencias/aplicacion/fachada-grpc-web.txt)).
- [Prueba de punta a punta](../../pruebas/integracion/ejecutar.sh): compra y validación desde Chrome pasando por Traefik y Envoy ([salida](../evidencias/aplicacion/punta-a-punta/resultado.txt)).
- Falta en GCP, con el dominio y el certificado reales.
