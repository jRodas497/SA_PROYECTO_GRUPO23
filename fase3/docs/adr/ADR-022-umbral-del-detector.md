# ADR-022: Umbral y parámetros del detector Random Cut Forest

- **Estado:** propuesto por Aplicación (T21, T22). Falta acordar con Operación el SLO y la regla de alerta, y calibrar en GCP.
- **Fecha:** 2026-12-22
- **Relacionado:** ADR-012 (objetivo de latencia), [guía del detector](../../detector/README.md), [métricas y alertas](../aplicacion.md#para-operación).

## Contexto

La Fase 3 pide un detector con Random Cut Forest que avise de una anomalía antes de que se incumpla el SLO. Un puntaje no dice nada sin un umbral: muy bajo, alerta en cada despliegue; muy alto, llega tarde.

«Incumplir el SLO» se puede medir de dos formas, y el resultado depende de cuál se use:

- **SLI fuera del objetivo:** en el último minuto, más del 1 % de las llamadas falló o tardó más de 0,5 s.
- **Presupuesto agotado:** las llamadas malas ya sumaron todo lo que el objetivo del 99 % permite en una hora.

El 99 %, los 0,5 s y la hora son provisionales. Los tiene que fijar Operación.

## Decisión

| Parámetro | Valor |
|---|---|
| Árboles y muestra | 100 árboles, 128 lecturas por árbol |
| Ventana | 8 lecturas de 5 s |
| Señales | p95, proporción de errores y tráfico, normalizados; `rate()` de 1 minuto |
| **Umbral de `pagos`** | **2,99** (el puntaje normal más alto, por 1,5) |
| **Alerta** | puntaje sobre el umbral durante **30 s** |
| Semilla | 23 |

- **El umbral sale solo de datos normales**, no de las fallas inyectadas.
- **Lo normal incluye despliegues.** Al reemplazar un pod, el tráfico medido cae hasta un minuto sin que falle nada, porque el pod nuevo no tiene `rate()` hasta su segundo scrape.
- **Entre combinaciones que tardan casi lo mismo se elige la de más margen**, porque el tramo normal medido es corto.
- **El umbral se publica como métrica**, y la regla de Prometheus lo compara: cambiar de modelo no obliga a cambiar la regla.

## Resultados

Medidos con el servicio de Pagos real, PostgreSQL, Prometheus y k6, **en un solo equipo y no en GCP**.

**Calibración** ([informe](../evidencias/aplicacion/detector/calibracion.md)): 0 falsas alarmas y 6 de 6 fallas detectadas. Tres de esas fallas y un despliegue estaban reservados.

**Prueba independiente en vivo** ([informe](../evidencias/aplicacion/detector/en-vivo/informe.md)), con el detector y la alerta de Prometheus funcionando, y con fallas y carga que no se usaron al calibrar. Segundos desde la inyección:

| Episodio | Alerta | SLI fuera del objetivo | Presupuesto agotado | La alerta llega |
|---|---|---|---|---|
| 250 ms de latencia | 85 | no | no | sin que se incumpla el SLO |
| 12 % de fallas | 89 | 24 | no | 65 s después del SLI; el presupuesto no se agotó |
| 600 ms de latencia | 78 | 28 | 108 | 50 s después del SLI, **30 s antes del presupuesto** |
| 40 % de fallas | 95 | 30 | 170 | 65 s después del SLI, **75 s antes del presupuesto** |
| Dos despliegues sin falla | no | no | no | ninguna falsa alarma |

**Lo que esto permite afirmar:** la alerta se adelanta al agotamiento del presupuesto de una hora en las dos fallas que lo agotaron. **No se adelanta al SLI** en las tres fallas que lo sacaron del objetivo. Una falla inyectada de golpe daña las llamadas en segundos, mientras que la alerta espera el scrape, la ventana de 1 minuto y los 30 s sostenidos.

## El primer intento falló

Con un entrenamiento sin despliegues y un umbral de 1,12, la calibración parecía correcta, pero la [prueba en vivo](../evidencias/aplicacion/detector/intento-1/en-vivo/informe.md) dio **dos falsas alarmas** en torno a despliegues sin falla. Además, la alerta de la falla de 800 ms no se cuenta como detección: salió a los 18 s con una regla que exige 30, así que la condición venía de antes. Por eso ahora el informe marca ese caso.

Cambiaron los datos normales, el cálculo del umbral y el margen, y se volvió a medir. Los datos y los informes del intento están en [`intento-1`](../evidencias/aplicacion/detector/intento-1/).

## Alternativas

| Alternativa | Por qué no |
|---|---|
| Umbral fijo sobre el p95 | No ve errores ni caídas de tráfico, y la tarea pide un bosque real |
| Alertar con una sola lectura | Más rápido, pero un pico aislado avisaría |
| Quitar el tráfico de las señales | Elimina las falsas alarmas de los despliegues, pero deja de verse una caída de las llamadas |
| El umbral más rápido, sin mirar el margen | Es lo que falló en el primer intento |

## Consecuencias y límites

- **Solo `pagos` está calibrado.** El monolito e Inventario usan ese mismo umbral por defecto, sin comprobar.
- **Pocos datos:** 20 minutos de entrenamiento, 12 de validación y menos de una hora en vivo. No alcanzan para estimar cuántas falsas alarmas habría por semana.
- **La medición tuvo una interrupción:** el equipo se reinició entre el tramo normal y las fallas. Esas lecturas se descartaron.
- **Complementa las alertas de SLO, no las reemplaza.** Para una falla brusca avisa antes una alerta de consumo rápido del presupuesto; el detector sirve además para cambios que no llegan a dañar el SLO, como los 250 ms.
- **Un cambio de carga o de nodos obliga a calibrar otra vez.** El modelo queda registrado en MLflow con sus datos, parámetros y métricas ([prueba local](../evidencias/aplicacion/detector/mlflow.txt)).
