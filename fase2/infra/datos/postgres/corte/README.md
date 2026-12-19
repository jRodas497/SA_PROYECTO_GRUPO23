# Corte de Inventario en el clúster

Este documento ordena los pasos del corte en el clúster. Cada paso usa una de estas piezas:

- **Copia, pausa y equivalencia:** los scripts de [servicios/inventario/corte](../../../../servicios/inventario/corte/README.md), que son de Aplicación. El porqué de cada paso está en las secciones 9 a 11 de [inventario.md](../../../../docs/contratos/inventario.md).
- **Consola:** el pod donde se corren esos scripts. Se maneja con [consola-corte.sh](consola-corte.sh).
- **Ruteo:** la pausa y el cambio de destino de la fachada.
- **Destino del monolito:** se cambia con `TICKETERA_INVENTARIO_DESTINO`.
- **Escritor único:** [corte.sh](corte.sh) le quita al monolito el acceso al esquema viejo.

| Archivo | Qué hace |
|---|---|
| [consola-corte.sh](consola-corte.sh) | Crea, abre y borra el pod `corte-inventario`. Tiene PostgreSQL 18 (`psql`, `pg_dump`, `pg_restore`), los scripts en `/corte` y las dos conexiones tomadas de Secrets. |
| [corte.sh](corte.sh) | Revoca o restaura los permisos del rol `monolito` sobre el esquema `inventario` (o `pagos`) de la base `ticketera`. |

## Antes del corte

- **Base y credenciales:** la base `inventario`, su esquema y su usuario los crea [crear-bases.sh](../crear-bases.sh). El Secret `inventario-bd` lo crea [crear-secretos.sh](../../../secretos/crear-secretos.sh). El ConfigMap `plataforma-direcciones` lo crea [direcciones.sh](../../../k8s/direcciones.sh). Todo existe antes de instalar el chart, así que el hook `migrar` encuentra la base y el Secret.
- **Monolito:** corre con `TICKETERA_INVENTARIO_DESTINO=en-proceso`, el valor por defecto del chart.
- **Imagen de Inventario:** tiene que estar publicada (`imagen.tag`).

## Procedimiento

`<sha>` es el tag de la imagen. Los comandos de Helm se corren desde `fase2/`. Los de la consola se corren dentro del pod, en `/tmp`.

### Preparación (sin afectar la venta)

1. Instalar Inventario sin réplicas. El hook `migrar` crea las tablas en la base `inventario` antes que el resto del chart:

   ```bash
   helm upgrade --install inventario charts/inventario -n aplicacion --wait \
     --set imagen.tag=<sha> --set autoescalado.habilitado=false --set replicas=0
   ```

2. Abrir la consola:

   ```bash
   infra/datos/postgres/corte/consola-corte.sh crear
   infra/datos/postgres/corte/consola-corte.sh entrar
   ```

3. Ensayar la copia y la comparación. Se puede repetir; como el monolito sigue escribiendo, las salidas pueden no coincidir:

   ```sh
   /corte/copiar_inventario.sh
   en_origen /corte/equivalencia.sql > origen.txt
   en_destino /corte/equivalencia.sql > destino.txt
   diff origen.txt destino.txt && echo iguales
   ```

### Ventana del corte (lo más corta posible)

4. Pausar `ReservarAsiento` en la fachada. Envoy responde `UNAVAILABLE` sin llamar a nadie. La configuración de Envoy es estática y el cambio reinicia sus pods uno por uno, así que con `--wait` el comando termina cuando ya todos tienen la pausa:

   ```bash
   helm upgrade fachada charts/fachada -n plataforma --reuse-values --wait \
     --set rutas.reservarAsiento.destino=rechazar
   ```

5. Congelar los asientos y las reservas en la base vieja, y esperar a que se vacíe la outbox. Si Kafka está caído, se puede seguir: esas filas las publica el servicio nuevo.

   ```sh
   en_origen /corte/pausar_escrituras.sql
   en_origen /corte/filas_publicables.sql
   ```

6. Pasar el monolito a `grpc`. El cambio de valores reinicia sus pods:

   ```bash
   helm upgrade monolito charts/monolito -n aplicacion --reuse-values --wait \
     --set entorno.TICKETERA_INVENTARIO_DESTINO=grpc
   ```

7. Copiar y comparar. Si hubo ensayo, el destino ya tiene filas y hay que reemplazarlas. Las dos salidas tienen que ser idénticas; si no lo son, se sigue el Rollback A.

   ```sh
   CORTE_CONFIRMAR_VACIAR="$CORTE_DESTINO_BASE" /corte/copiar_inventario.sh --vaciar
   en_origen /corte/equivalencia.sql > origen.txt
   en_destino /corte/equivalencia.sql > destino.txt
   diff origen.txt destino.txt && echo iguales
   ```

8. Arrancar Inventario con su HPA:

   ```bash
   helm upgrade inventario charts/inventario -n aplicacion --reuse-values --wait \
     --set autoescalado.habilitado=true
   ```

9. Enviar los dos métodos públicos al servicio. Esto también quita la pausa. Después se hace una compra de prueba.

   ```bash
   helm upgrade fachada charts/fachada -n plataforma --reuse-values --wait \
     --set rutas.obtenerDisponibilidad.destino=inventario \
     --set rutas.reservarAsiento.destino=inventario
   ```

### Después del corte

10. Sembrar, solo si hay eventos nuevos en `DistribucionDeEventos`. Nunca antes del paso 7:

    ```bash
    helm upgrade inventario charts/inventario -n aplicacion --reuse-values --wait \
      --set trabajos.sembrar.habilitado=true
    ```

11. Dejar al monolito fuera del esquema viejo:

    ```bash
    kubectl -n datos exec -i postgres-0 -- sh -s inventario revocar < infra/datos/postgres/corte/corte.sh
    ```

    Con `TICKETERA_INVENTARIO_DESTINO=grpc` (paso 6), el monolito ya no migra ni lee el esquema `inventario`, porque `ModulosDePersistencia.de(...)` lo deja fuera. Por eso sigue arrancando sin acceso a él; lo comprueba `MonolitoSinAccesoAInventarioTest` con este mismo `corte.sh`. La imagen del monolito tiene que incluir ese cambio (PR #23 o posterior). Si en un rollback el monolito vuelve a `en-proceso`, primero se corre `restaurar`, como dice el Rollback B.

12. Cerrar la consola con `infra/datos/postgres/corte/consola-corte.sh borrar`.

Después del paso 9 no se vuelve a copiar del monolito al servicio, porque se borrarían reservas nuevas.

## Rollback

**A. Antes del paso 8 (el servicio no recibió escrituras):**

```sh
en_origen /corte/reanudar_escrituras.sql
```

```bash
helm upgrade monolito charts/monolito -n aplicacion --reuse-values --wait --set entorno.TICKETERA_INVENTARIO_DESTINO=en-proceso
helm upgrade fachada charts/fachada -n plataforma --reuse-values --wait --set rutas.reservarAsiento.destino=monolito
```

**B. Después del paso 8 (el servicio ya escribió):** hay que devolver los datos, o el monolito podría vender dos veces un asiento. Es el rollback del README de Aplicación, con dos precisiones de la plataforma:

1. Pausar de nuevo con `--set rutas.reservarAsiento.destino=rechazar`. `obtenerDisponibilidad` sigue en `inventario`: con `grpc`, el monolito tiene apagado su `InventarioService`.
2. Si se corrió el paso 11, primero restaurar los permisos. Sin ellos, el usuario del monolito no puede quitar el disparador ni recibir la copia:

   ```bash
   kubectl -n datos exec -i postgres-0 -- sh -s inventario restaurar < infra/datos/postgres/corte/corte.sh
   ```

3. Con la consola abierta, esperar la outbox del servicio y dejar Inventario sin réplicas:

   ```sh
   en_destino /corte/filas_publicables.sql
   ```

   ```bash
   helm upgrade inventario charts/inventario -n aplicacion --reuse-values --wait \
     --set autoescalado.habilitado=false --set replicas=0
   ```

4. Invertir las conexiones dentro de la consola. El origen pasa a ser la base nueva y el destino la vieja:

   ```sh
   u=$CORTE_ORIGEN_USUARIO c=$CORTE_ORIGEN_CONTRASENA
   export CORTE_ORIGEN_BASE=inventario CORTE_ORIGEN_USUARIO="$CORTE_DESTINO_USUARIO" CORTE_ORIGEN_CONTRASENA="$CORTE_DESTINO_CONTRASENA"
   export CORTE_DESTINO_BASE=ticketera CORTE_DESTINO_USUARIO="$u" CORTE_DESTINO_CONTRASENA="$c"
   unset u c
   ```

5. Quitar el disparador de la base vieja, copiar y comparar. Con el disparador puesto, la copia falla sin cambiar nada.

   ```sh
   en_destino /corte/reanudar_escrituras.sql
   CORTE_CONFIRMAR_VACIAR="$CORTE_DESTINO_BASE" /corte/copiar_inventario.sh --vaciar
   en_origen /corte/equivalencia.sql > origen.txt
   en_destino /corte/equivalencia.sql > destino.txt
   diff origen.txt destino.txt && echo iguales
   ```

6. Pasar el monolito a `en-proceso`. Después, devolver `obtenerDisponibilidad` y `reservarAsiento` a `monolito` en un solo `helm upgrade` de la fachada; eso también quita la pausa.

## Qué no se ha comprobado

Nada de esto se ha corrido todavía en el clúster: la consola, los hooks `migrar` y `sembrar`, la pausa en la fachada ni el procedimiento completo. Cuánto dura la ventana (pasos 4 a 9) se mide en un ensayo completo.
