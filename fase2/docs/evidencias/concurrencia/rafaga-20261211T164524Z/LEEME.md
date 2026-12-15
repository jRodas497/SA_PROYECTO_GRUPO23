# Corrida de 200 solicitudes simultáneas, 2026-12-11

**Resultado: PASA.** 1 reserva exitosa, 199 `FAILED_PRECONDITION`, 0 respuestas inesperadas. En PostgreSQL: el asiento quedó `RESERVADO`, con una sola reserva viva y un solo `ReservaCreada` en la Outbox, que el publicador llevó a Kafka una vez.

## Con qué código

| Parte | Versión |
|---|---|
| `develop` | `edefab2` (relay de la Outbox, monolito en Compose) |
| Inventario | rama `feature/inventario-nucleo` en `192eb16`, **fusionada sin commit** en una copia local. Su código no se modificó; solo se resolvió un conflicto en una tabla de `fase1/README.md` |
| Scripts de prueba | los de Operación de este cambio |

El sistema se levantó con `docker compose up -d --build` (monolito incluido) y la prueba apuntó a `127.0.0.1:19090`.

## Preparación

No existe todavía la semilla oficial del inventario. Los 72 asientos del evento se copiaron de Catálogo con [`pruebas/sembrar_asientos.sh`](../../../../pruebas/sembrar_asientos.sh), que hace el mismo `INSERT ... ON CONFLICT DO NOTHING` que el puerto `InicializarAsientos`. No se tocó ningún otro dato.

## Qué falta

- Repetirla cuando Inventario esté fusionado en `develop`, para que el commit registrado sea uno real.
- La prueba complementaria (`completar_compra.py`: comprar la reserva ganadora y verificar un solo boleto) necesita Órdenes y Pagos.

## Archivos

| Archivo | Contenido |
|---|---|
| [parametros.txt](parametros.txt) | comando, herramienta, evento y asiento |
| [k6.txt](k6.txt) | salida completa de k6 |
| [base_de_datos.txt](base_de_datos.txt) | estado final en PostgreSQL |
| [kafka.txt](kafka.txt) | fila de la Outbox, mensaje en `reserva-creada` con sus headers y registros JSON de la ganadora |
| [resultado.txt](resultado.txt) | veredicto |
