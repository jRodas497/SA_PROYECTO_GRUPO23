# Corte de datos de Pagos

Pasa los pagos del monolito (base `ticketera`) a la base del servicio (`pagos`) y cambia quién los escribe. En todo momento hay un solo escritor.

**La venta no se detiene.** Solo se congelan los cobros. Las órdenes nuevas esperan en `PENDIENTE_PAGO` y la Saga vuelve a pedir el cobro cada segundo, así que se cobran al terminar. La reserva dura 10 minutos: ese es el límite para la ventana.

| Archivo | Dónde se corre | Qué hace |
|---|---|---|
| `pausar_escrituras.sql` | origen | Espera a los cobros en curso e impide escribir en `pagos.pagos`. Los eventos siguen saliendo |
| `copiar_pagos.sh` | consola | Copia los pagos y su Outbox en una transacción |
| `equivalencia.sql` | origen y destino | Conteo y dinero por estado, y una huella `md5` de cada tabla |
| `reanudar_escrituras.sql` | origen | Quita la pausa |

`copiar_pagos.sh` reemplaza lo que haya en el destino, para poder ensayarlo. Si el destino tiene un pago que el origen no conoce, o uno más reciente, **se niega y no cambia nada**: copiar encima borraría cobros hechos.

## Antes

- La imagen de Pagos está publicada y existen la base, el Secret `pagos-bd` y el ConfigMap `plataforma-direcciones`.
- El monolito puede cobrar por gRPC (`TICKETERA_PAGOS_DESTINO=grpc`, contrato §13, D4) y en ese modo no migra el esquema `pagos`. Quedó hecho en T04 (PR #23 y #26, P-4 de [acuerdos-infra](../../../docs/acuerdos-infra.md#14-pendientes-y-dependencias)).

## Procedimiento

Los comandos se corren desde `fase2/`. `<sha>` es el tag de la imagen.

### Preparación

1. Instalar Pagos y dejarlo sin réplicas. La primera instalación crea las tablas y comprueba la imagen, el Secret y las sondas. Con réplicas encendidas, el servicio aprobaría y publicaría los pagos del ensayo.

   ```bash
   helm upgrade --install pagos charts/pagos -n aplicacion --wait --set imagen.tag=<sha>
   helm upgrade pagos charts/pagos -n aplicacion --reuse-values --wait \
     --set autoescalado.habilitado=false --set replicas=0
   ```

2. Abrir la consola. Trae `psql` 18, estos archivos en `/corte` y las dos conexiones:

   ```bash
   infra/datos/postgres/corte/consola-corte.sh crear pagos
   infra/datos/postgres/corte/consola-corte.sh entrar pagos
   ```

3. Ensayar dentro de la consola, las veces que haga falta. Si el monolito cobra durante el ensayo, es normal que haya diferencias:

   ```sh
   /corte/copiar_pagos.sh
   en_origen /corte/equivalencia.sql > origen.txt
   en_destino /corte/equivalencia.sql > destino.txt
   diff origen.txt destino.txt && echo iguales
   ```

### Ventana

4. Pausar los cobros del monolito (en la consola):

   ```sh
   en_origen /corte/pausar_escrituras.sql
   ```

5. Repetir la copia y la comparación del paso 3. Tiene que decir `iguales`. Si no, seguir la vuelta atrás A.

6. Encender Pagos:

   ```bash
   helm upgrade pagos charts/pagos -n aplicacion --reuse-values --wait --set autoescalado.habilitado=true
   ```

7. Pasar el monolito a gRPC y hacer una compra de prueba:

   ```bash
   helm upgrade monolito charts/monolito -n aplicacion --reuse-values --wait \
     --set entorno.TICKETERA_PAGOS_DESTINO=grpc
   ```

### Después

8. Quitarle al monolito el acceso al esquema viejo y cerrar la consola:

   ```bash
   kubectl -n datos exec -i postgres-0 -- sh -s pagos revocar < infra/datos/postgres/corte/corte.sh
   infra/datos/postgres/corte/consola-corte.sh borrar pagos
   ```

## Vuelta atrás

**A. Antes del paso 6.** El servicio no ha escrito nada. Basta con quitar la pausa:

```sh
en_origen /corte/reanudar_escrituras.sql
```

**B. Después del paso 6.** El monolito no conoce los cobros nuevos y los repetiría, así que primero se le devuelven:

1. Apagar Pagos. Los cobros esperan, como en la ventana:

   ```bash
   helm upgrade pagos charts/pagos -n aplicacion --reuse-values --wait \
     --set autoescalado.habilitado=false --set replicas=0
   ```

2. Si ya se hizo el paso 8, devolver los permisos y volver a crear la consola:

   ```bash
   kubectl -n datos exec -i postgres-0 -- sh -s pagos restaurar < infra/datos/postgres/corte/corte.sh
   ```

3. En la consola, invertir las conexiones, quitar la pausa y copiar:

   ```sh
   u=$CORTE_ORIGEN_USUARIO c=$CORTE_ORIGEN_CONTRASENA
   export CORTE_ORIGEN_BASE=pagos CORTE_ORIGEN_USUARIO="$CORTE_DESTINO_USUARIO" CORTE_ORIGEN_CONTRASENA="$CORTE_DESTINO_CONTRASENA"
   export CORTE_DESTINO_BASE=ticketera CORTE_DESTINO_USUARIO="$u" CORTE_DESTINO_CONTRASENA="$c"
   unset u c

   en_destino /corte/reanudar_escrituras.sql
   /corte/copiar_pagos.sh
   en_origen /corte/equivalencia.sql > origen.txt
   en_destino /corte/equivalencia.sql > destino.txt
   diff origen.txt destino.txt && echo iguales
   ```

4. Volver el monolito a `TICKETERA_PAGOS_DESTINO=en-proceso`. Los eventos que quedaron pendientes los publica él.

## Por qué no se pierde ni se repite un cobro

- **Cobro en curso al pausar:** `CREATE TRIGGER` espera a que termine, así que entra en la copia.
- **Cobro que la Saga repite después del corte:** se copió con su `orden_id`, y el servicio devuelve el mismo pago sin cobrar otra vez.
- **Evento pendiente:** se copia con su `id`. Si lo envían el monolito y el servicio, los consumidores descartan el segundo por `eventId`.
- **Pago tardío pendiente:** lo aprueba el servicio a su hora.

Por eso tampoco hace falta esperar a que se vacíe la Outbox. `equivalencia.sql` compara el contenido de los eventos y no si ya se enviaron, porque el monolito sigue enviando los suyos.

## Qué se ha comprobado

- `go test ./corte` corre los scripts en un PostgreSQL real, con las bases y los roles de `crear-bases.sh` y la migración real del monolito. Cubre los casos de arriba y la vuelta atrás B.
- El 16/12 se hizo el procedimiento en un clúster local de un nodo (kind, Kubernetes 1.36) con 5000 pagos, salvo el paso 7. Pausar, copiar y comparar tardó 0,6 s. Pagos atendió a los 7 s, y `helm --wait` terminó a los 44 s por la espera de `segundosListo`.

- El 2026-12-18 se hizo completo en el clúster de GCP, con el monolito real e incluido `revocar` ([documento técnico, sección 6](../../../docs/README.md#6-corte-de-datos-con-escritor-único)). La compra posterior al corte dejó un solo pago, un solo boleto y un solo `BoletoEmitido` ([evidencia](../../../docs/evidencias/flujo/flujo-gcp-20261218T231434Z.txt)).
