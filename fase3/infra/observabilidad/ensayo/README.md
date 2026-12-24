# Ensayo de alertas

**Guion listo, ensayo pendiente.** Con [`ensayo.sh`](ensayo.sh) se provoca cada falla de a una, se mide cuánto tarda en llegar su alerta y se deja todo como estaba. La tabla de resultados se llena con lo que se mida en el clúster. Lo que no se midió queda vacío.

Reglas:

- Mismas reglas que el [ensayo de Plataforma](../../../docs/plataforma-ensayo.md): ventana autorizada, nadie despliega durante el ensayo y una falla a la vez.
- **Después de cada falla se restaura** con `ensayo.sh restaurar <escenario>` y se espera a que la alerta pase a resuelta antes de seguir con la siguiente.
- Las fallas tocan producción: durante `reserva-lenta` y `kafka-lag` no se vende.

## Antes de empezar

```bash
cd fase3
export KUBECONFIG=$PWD/infra/ansible/kubeconfig/plataforma.yaml
infra/observabilidad/ensayo/ensayo.sh alertas   # solo Watchdog; si hay otra, se resuelve primero
infra/observabilidad/ensayo/ensayo.sh correo    # comprueba que llegan los dos correos de prueba
```

- Las alertas de los SLO necesitan compras en curso: más de 3 llamadas de la compra por minuto para el consumo rápido y más de una cada 100 segundos para el lento. Mientras dura la falla, alguien compra desde el navegador o corre una carga contra el sitio.
- `AnomaliaDetectada` necesita lo mismo que pide el [ADR-022](../../../docs/adr/ADR-022-umbral-del-detector.md): tráfico constante de al menos 0,5 llamadas por segundo a Pagos.
- Prometheus y Alertmanager tienen disco `local-path`: se anota en qué worker están (`kubectl -n observabilidad get pods -o wide`), porque apagar ese worker deja el ensayo sin alertas.

## Escenarios

En una terminal se provoca la falla y en otra se espera la alerta:

```bash
E=infra/observabilidad/ensayo/ensayo.sh
$E provocar pagos-errores        # terminal 1
$E esperar CompraConsumoRapido   # terminal 2: dice a los cuántos segundos llegó
$E restaurar pagos-errores       # terminal 1
```

| Escenario | Alerta | Tiempo esperado | Sección del runbook |
|---|---|---|---|
| `pagos-errores` | `CompraConsumoRapido` | ~3,5 min con un 25 % de cobros fallidos | [CompraConsumoRapido](../../../docs/operacion-runbook.md#compraconsumorapido) |
| `pagos-latencia` | `AnomaliaDetectada` (`objetivo=pagos`) | 80 a 95 s | [Latencia inyectada](../../../docs/operacion-runbook.md#latencia-inyectada) |
| `reserva-lenta` | `ReservaConsumoRapido` | ~4 min | [ReservaConsumoRapido](../../../docs/operacion-runbook.md#reservaconsumorapido) |
| `pagos-caido` | `ServicioCaido` (`servicio=pagos`) | ~1 min 15 s | [ServicioCaido](../../../docs/operacion-runbook.md#serviciocaido) |
| `detector-apagado` | `DetectorSinDatos` | ~1 a 2 min 15 s | [DetectorSinDatos](../../../docs/operacion-runbook.md#detectorsindatos) |
| `kafka-lag` | `KafkaLagAlto` | ~2 min 15 s | [KafkaLagAlto](../../../docs/operacion-runbook.md#kafkalagalto) |
| `certificado` | `CertificadoNoListo` | ~2 min 15 s | [Secret del certificado borrado](../../../docs/operacion-runbook.md#secret-del-certificado-borrado) |
| VM apagada, a mano | `NodoNoListo` | ~2 min | [Máquina apagada](../../../docs/operacion-runbook.md#máquina-apagada) |

Los tiempos esperados salen de las pruebas de promtool (`reglas/pruebas/`) y del cálculo del [ADR-018](../../../docs/adr/ADR-018-slos-y-alertas.md). No cuentan el scrape de 15 s ni la evaluación de las reglas, que agregan hasta medio minuto.

Detalles de cada escenario:

- **`pagos-errores`** y **`pagos-latencia`** agregan la variable al Deployment de Pagos con `kubectl set env`, y `restaurar` la quita. El próximo despliegue del pipeline también la quita. Con `FALLAS=5`, en vez de la alerta rápida llega `CompraConsumoLento`, a los ~14 min.
- **`reserva-lenta`** bloquea `inventario.asientos_evento` en el primario durante `BLOQUEO_S` segundos (480 por defecto). Las lecturas siguen y las reservas esperan. El comando queda en primer plano. `restaurar` corta la sesión desde otra terminal. Ctrl+C en la primera no basta, porque la sesión sigue en el pod.
- **`pagos-caido`**, **`detector-apagado`** y **`kafka-lag`** guardan las réplicas en la anotación `ensayo.ticketera/replicas` del Deployment antes de llevarlo a cero, y `restaurar` vuelve a ese número. `pagos-caido` también dispara `CompraConsumoRapido` si hay compras. `detector-apagado` también dispara `ServicioCaido` del detector.
- **`kafka-lag`** detiene el monolito (llega también `ServicioCaido`) y retrocede el grupo `ordenes-saga` 150 mensajes por partición en `pago-aprobado`. Si el tópico tiene menos mensajes, el lag no pasa de 100 y la alerta no llega: `--describe` lo muestra al final. Al volver, la Saga lee otra vez esos eventos. Eso es seguro porque cada paso de la Saga es idempotente (`OrquestadorDeCompra`).
- **`certificado`** cambia el emisor de `ticketera-tls` por uno que no existe y guarda el original en la anotación `ensayo.ticketera/emisor`. El Secret no cambia y el sitio sigue con el certificado bueno. Si la anotación se perdió, el emisor se devuelve con `ansible-playbook borde.yml`.

## Resultados

Se anota la hora UTC que imprime el script (`provocar` y `esperar`) y la del correo recibido.

| Escenario | Falla (UTC) | Alerta en firing | Correo [ALERTA] | Restaurado | Correo [RESUELTA] | Notas |
|---|---|---|---|---|---|---|
| `pagos-errores` | | | | | | |
| `pagos-latencia` | | | | | | |
| `reserva-lenta` | | | | | | |
| `pagos-caido` | | | | | | |
| `detector-apagado` | | | | | | |
| `kafka-lag` | | | | | | |
| `certificado` | | | | | | |
| VM apagada | | | | | | |

Si una alerta no llega en el tiempo esperado o se dispara otra que no debía, se abre un postmortem con la [plantilla](../../../docs/operacion-postmortem.md).
