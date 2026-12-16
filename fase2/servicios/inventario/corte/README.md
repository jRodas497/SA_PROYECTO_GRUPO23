# Corte de datos de Inventario

Estos scripts pasan los datos de Inventario de la base del monolito (origen) a la base del servicio nuevo (destino). El servicio no los ejecuta: se corren a mano desde un pod que tenga el cliente de PostgreSQL 18, porque la imagen del servicio no trae `psql` ni `pg_dump`. El porqué de cada paso está en las secciones 11 y 12 de [inventario.md](../../../docs/contratos/inventario.md).

| Archivo | Dónde se corre | Qué hace |
|---|---|---|
| `pausar_escrituras.sql` | origen | pone un disparador que impide escribir en `asientos_evento` y `reservas` |
| `reanudar_escrituras.sql` | origen | quita el disparador |
| `filas_publicables.sql` | la base que está publicando | espera a que no queden filas publicables en la outbox |
| `copiar_inventario.sh` | desde el pod, contra las dos | copia las tres tablas en una sola transacción |
| `equivalencia.sql` | origen y destino | saca conteos por estado y sumas `md5` para comparar |

## Variables

| Variable | Por defecto |
|---|---|
| `CORTE_ORIGEN_HOST`, `CORTE_ORIGEN_BASE`, `CORTE_ORIGEN_USUARIO`, `CORTE_ORIGEN_CONTRASENA` | sin valor |
| `CORTE_ORIGEN_PUERTO` | 5432 |
| `CORTE_DESTINO_HOST`, `CORTE_DESTINO_BASE`, `CORTE_DESTINO_USUARIO`, `CORTE_DESTINO_CONTRASENA` | sin valor |
| `CORTE_DESTINO_PUERTO` | 5432 |
| `CORTE_CONFIRMAR_VACIAR` | sin valor; solo para `--vaciar` |
| `TICKETERA_EVENTOS_MAXIMO_INTENTOS` | 20; tiene que ser el mismo del publicador |
| `CORTE_ESPERA_MAXIMA_S` | 300 |

Las contraseñas se ponen en el pod desde un Secret. Los scripts no las imprimen.

El usuario de origen tiene que poder crear una función y disparadores en el esquema `inventario`, y el de destino tiene que poder vaciar e insertar en las tres tablas. [CONFIRMAR] con qué usuarios se va a correr.

Los archivos `.sql` usan las variables normales de `psql`, así que la conexión se arma al llamarlos:

```sh
# Conexiones para psql
en_origen() {
    PGHOST="$CORTE_ORIGEN_HOST" PGPORT="${CORTE_ORIGEN_PUERTO:-5432}" PGDATABASE="$CORTE_ORIGEN_BASE" \
        PGUSER="$CORTE_ORIGEN_USUARIO" PGPASSWORD="$CORTE_ORIGEN_CONTRASENA" psql -X -v ON_ERROR_STOP=1 -f "$1"
}
en_destino() {
    PGHOST="$CORTE_DESTINO_HOST" PGPORT="${CORTE_DESTINO_PUERTO:-5432}" PGDATABASE="$CORTE_DESTINO_BASE" \
        PGUSER="$CORTE_DESTINO_USUARIO" PGPASSWORD="$CORTE_DESTINO_CONTRASENA" psql -X -v ON_ERROR_STOP=1 -f "$1"
}
```

## Orden del corte

1. Preparar la base nueva, su usuario y el Secret, correr el Job que la migra y dejar el servicio instalado sin réplicas.
2. Ensayar sin detener nada: `./copiar_inventario.sh` y luego `equivalencia.sql` en las dos. Como el monolito sigue escribiendo, en un ensayo las salidas pueden no coincidir.
3. Pausar: la fachada rechaza `ReservarAsiento` y se corre `en_origen pausar_escrituras.sql`.
4. Esperar la outbox: `en_origen filas_publicables.sql`. Si Kafka está caído, se puede seguir y esas filas las publica el servicio nuevo.
5. Reiniciar el monolito con `TICKETERA_INVENTARIO_DESTINO=grpc`.
6. Copiar. Si se hizo el ensayo, el destino ya tiene datos y hay que reemplazarlos:

   ```sh
   CORTE_CONFIRMAR_VACIAR="$CORTE_DESTINO_BASE" ./copiar_inventario.sh --vaciar
   ```

7. Comparar. Las dos salidas tienen que ser idénticas:

   ```sh
   en_origen equivalencia.sql > origen.txt
   en_destino equivalencia.sql > destino.txt
   diff origen.txt destino.txt && echo iguales
   ```

   Si no coinciden, se corre `reanudar_escrituras.sql`, se vuelve a `en-proceso` y se quita la pausa de la fachada.
8. Arrancar el servicio, enviarle los métodos públicos desde la fachada, quitar la pausa de la fachada y hacer una compra de prueba.

Después del paso 8 no se vuelve a copiar en esta dirección, porque se borrarían reservas nuevas. El disparador se queda puesto en la base vieja.

`copiar_inventario.sh` se niega a copiar si alguna de las tres tablas del destino tiene filas. Con `--vaciar` las reemplaza, pero solo si `CORTE_CONFIRMAR_VACIAR` repite el nombre de la base destino. Antes de actuar muestra host y base de los dos lados. Si algo falla, el destino queda como estaba.

## Rollback

Si el servicio todavía no arrancó, alcanza con `reanudar_escrituras.sql`, volver a `en-proceso` y quitar la pausa.

Si el servicio ya recibió escrituras, hay que devolver los datos, o el monolito podría vender dos veces un asiento:

1. Pausar `ReservarAsiento` en la fachada.
2. Con las variables de origen apuntando a la base nueva, `en_origen filas_publicables.sql`. Después se deja el servicio sin réplicas.
3. Dejar las variables de origen en la base nueva y las de destino en la base vieja. Primero se quita el disparador de la base vieja (`en_destino reanudar_escrituras.sql`), porque con él la copia falla sin cambiar nada. Luego se copia con `--vaciar`.
4. Comparar con `equivalencia.sql`.
5. Reiniciar el monolito con `en-proceso`, devolver la ruta en la fachada y quitar la pausa.

## Qué esperar

- Mientras dura la pausa, la expiración del monolito falla en cada ciclo en el que haya una reserva vencida y deja el error en el log. Es lo esperado. Esas reservas las expira el servicio al arrancar [CONFIRMAR].
- También fallan confirmar y liberar. La Saga guarda el paso y lo vuelve a intentar [CONFIRMAR]. Si la reserva vence antes de que se pueda confirmar, el pago se revierte [CONFIRMAR], así que la pausa tiene que ser corta.
- Mientras dura la pausa, el comprador no puede reservar porque la fachada rechaza `ReservarAsiento`. La pausa tiene que ser lo más corta posible. Cuánto dura en la práctica todavía no se midió [CONFIRMAR]: depende de la espera de la outbox (hasta `CORTE_ESPERA_MAXIMA_S`), del reinicio del monolito, de la copia, de la comparación y del arranque del servicio, y se cronometra en un ensayo completo en un ambiente de prueba, con la pausa, el reinicio del monolito, la copia, la comparación y el arranque del servicio. El ensayo del paso 2, que solo copia y compara, no la mide.
- `pg_dump` avisa que hay llaves foráneas circulares entre las tablas. El script las resuelve cargando todo en una transacción y en orden.
- Con `destino=grpc` el monolito ya no siembra asientos. Los de un evento nuevo se crean con el modo `sembrar` del servicio, y antes hay que agregar el evento a su distribución. `sembrar` se corre **después** del corte: si se corre antes, la copia se niega porque el destino ya tiene filas ([inventario.md](../../../docs/contratos/inventario.md), sección 9).
- Con `destino=grpc` el monolito también apaga su `InventarioService`, así que sin la ruta en la fachada no se puede reservar.

## Prueba

`CorteDeInventarioTest` corre estos scripts dentro de un PostgreSQL de Testcontainers con una base de origen y otra de destino. Las dos usan la V1 del servicio. La base real de origen la migró el monolito, así que el ensayo del paso 2 sigue siendo necesario.
