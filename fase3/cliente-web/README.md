# Cliente web (T18, T19)

Aplicación para el teléfono: iniciar sesión, elegir asiento, pagar, recibir el boleto con su QR y, para el personal, escanearlo en la entrada. React y TypeScript, servida por nginx. Habla gRPC-Web con la fachada Envoy ([ADR-021](../docs/adr/ADR-021-puente-grpc-web.md)).

## Pantallas

| Dirección | Quién | Qué hace |
|---|---|---|
| `#/` | todos | Eventos con fecha, lugar y precio |
| `#/evento/<id>` | todos | Zonas y asientos; reserva el elegido |
| `#/compra/<reserva>` | comprador | Paga antes de que venza la reserva, sigue la orden y muestra el QR |
| `#/boletos` | comprador | Las compras hechas en este teléfono |
| `#/entrada/<evento>` | personal | Escanea con la cámara o a mano y dice si la persona puede entrar |

## Probarlo

Con Node 24 o superior:

```bash
npm ci
npm run simulado    # http://localhost:3000 con datos inventados: no necesita ningún servicio
npm run probar      # pruebas
npm run construir   # revisa tipos y genera dist/
```

Contra servicios de verdad, `npm run desarrollo` manda las llamadas gRPC-Web a `FACHADA_URL` (por defecto `http://127.0.0.1:18090`) e inicia sesión en el Keycloak de `public/config.json`. Para probar todo junto, con Keycloak, Envoy, Kafka y base de datos: [`../pruebas/integracion/ejecutar.sh`](../pruebas/integracion/ejecutar.sh).

La cámara solo funciona en `https://` o en `localhost`: es una regla de los navegadores. Desde un teléfono hace falta el dominio con TLS.

## Imagen y despliegue

```bash
docker build -t ticketera-cliente-web:local fase3/cliente-web
helm dependency build fase3/charts/cliente-web
helm upgrade --install cliente-web fase3/charts/cliente-web -n aplicacion --set imagen.tag=<sha12> --wait
helm rollback cliente-web 0 -n aplicacion --wait     # volver a la versión anterior
```

La misma imagen sirve para cualquier dominio. Su única variable es `TICKETERA_SEGURIDAD_EMISOR`, que el chart toma del ConfigMap `plataforma-direcciones`; con ella nginx genera `/config.json` y la política de contenido. `/salud` responde a las sondas.

## Seguridad

- **PKCE S256 y cliente público:** no hay ningún secreto en la aplicación. La dirección de regreso es exactamente `https://ticketera.<dominio>/`, sin comodines.
- **Tokens en `sessionStorage`:** se borran al cerrar la pestaña o al salir. Un script inyectado podría leerlos, así que la política de contenido no deja ejecutar scripts de otro origen ni enviar datos fuera del sitio y de Keycloak.
- **Nada sensible en direcciones ni registros:** el token viaja en `authorization` y nginx no escribe los parámetros de la dirección.
- **Los roles del cliente solo deciden qué se muestra.** El permiso lo revisa el servidor en cada llamada (`MatrizDePermisos`).
- **El QR no lleva datos personales:** es `TKT1.<id del boleto>.<secreto al azar>`. Se dibuja en el teléfono y no se guarda.
- **El pago es simulado** y no pide datos de tarjeta.

## Comportamiento que conviene conocer

- **Una llamada `CrearOrden` repetida no cobra dos veces:** el servidor devuelve la orden que ya existe para esa reserva.
- **Cada compra tiene un solo `x-correlation-id` y un solo `traceparent`**, desde la reserva hasta la orden. Es lo que hay que buscar en Loki y Jaeger.
- **Mis boletos depende del teléfono.** No existe un método para listar las órdenes de una persona, así que el cliente recuerda los ids. En otro teléfono la lista sale vacía, aunque los boletos siguen siendo válidos.
- **Si se pierde la respuesta de un escaneo**, "Reintentar" usa el mismo `escaneo_id` y el servidor repite la respuesta en vez de decir que el boleto ya se usó.

## Si algo falla

| Síntoma | Causa probable |
|---|---|
| Keycloak dice "Invalid parameter: redirect_uri" | La lista de redirecciones cambió. `ansible-playbook borde.yml` la devuelve |
| Después de entrar vuelve a la bienvenida con un error | El emisor de `/config.json` no es el que firma los tokens |
| Las llamadas dan 404 | Falta la ruta en `borde_rutas` o en `charts/fachada`, o la fachada es anterior a la 0.2.0 |
| "No tienes permiso" | El usuario no tiene el rol en Keycloak; un cambio de rol se nota al renovar el token |
| La cámara no abre | Permiso negado en el navegador, o la página no está en `https://` |

## Código generado

`src/gen` sale de `../../fase2/proto` con `npm run generar`. Se versiona para que la imagen se construya sin los `.proto`; después de cambiar un contrato hay que volver a generarlo.
