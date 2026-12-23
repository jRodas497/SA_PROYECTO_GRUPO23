# Calibración del detector Random Cut Forest

Datos: **local**. Servicio de Pagos real en un solo equipo, con PostgreSQL y Prometheus reales, carga de k6 y fallas inyectadas con PAGOS_LATENCIA y PAGOS_FALLAS_PORCENTAJE. Lo normal incluye un despliegue sin cambios cada 4 minutos. El equipo se quedó sin memoria y se reinició entre el tramo normal y los episodios: la validación termina antes de ese momento y las lecturas de la interrupción se descartaron. No es evidencia de producción: en GCP hay que calibrar otra vez.

## Modelo elegido

| Parámetro | Valor |
|---|---|
| Árboles | 100 |
| Muestra por árbol | 128 |
| Ventana | 8 lecturas de 5 s |
| Margen sobre lo normal | 1.50 |
| Umbral de pagos | 2.99 |
| Semilla | 23 |

Sobre 0.27 h de datos normales que el bosque no usó para entrenar: 0 falsas alarmas en la parte de calibración y 0 en la reservada. El 0.00 % de las lecturas sueltas pasa el umbral.

## Episodios

Segundos desde la inyección. Alarma: 6 lecturas seguidas sobre el umbral. SLI: más de 1.00 % de llamadas malas (error o más de 0.5 s). Presupuesto: se agota el de una hora.

| Episodio | Conjunto | Puntaje máximo | Alarma | SLI | Presupuesto | Resultado |
|---|---|---|---|---|---|---|
| latencia de 100 ms | calibracion | 6.62 | 59 s | — | — | detectado; el presupuesto no se agotó |
| 5 % de fallas | calibracion | 3.48 | 86 s | 31 s | — | detectado; el presupuesto no se agotó |
| latencia de 400 ms | calibracion | 6.54 | 58 s | — | — | detectado; el presupuesto no se agotó |
| latencia de 200 ms | prueba | 6.47 | 50 s | — | — | detectado; el presupuesto no se agotó |
| 10 % de fallas | prueba | 4.67 | 77 s | 32 s | — | detectado; el presupuesto no se agotó |
| despliegue sin falla | prueba | 1.17 | — | — | — | control sin alarma |
| latencia de 700 ms | prueba | 6.56 | 56 s | 31 s | — | detectado; el presupuesto no se agotó |

## Combinaciones probadas

No aparecen las que piden más lecturas de las que tiene el entrenamiento.

| Árboles | Muestra | Ventana | Margen | Falsas alarmas | Omitidos (calibración) | Demora media |
|---|---|---|---|---|---|---|
| 100 | 128 | 8 | 1.50 | 0 | 0 de 3 | 67.67 s |
| 50 | 128 | 4 | 1.25 | 0 | 0 de 3 | 61.00 s |
| 100 | 128 | 4 | 1.25 | 0 | 0 de 3 | 61.00 s |
| 50 | 64 | 4 | 1.25 | 0 | 0 de 3 | 62.67 s |
| 100 | 64 | 4 | 1.25 | 0 | 0 de 3 | 62.67 s |
| 100 | 64 | 8 | 1.25 | 0 | 0 de 3 | 62.67 s |
| 100 | 128 | 8 | 1.25 | 0 | 0 de 3 | 62.67 s |
| 50 | 64 | 8 | 1.25 | 0 | 0 de 3 | 64.33 s |
| 50 | 128 | 8 | 1.25 | 0 | 0 de 3 | 64.33 s |
| 50 | 64 | 4 | 1.10 | 0 | 0 de 3 | 61.00 s |
| 50 | 64 | 8 | 1.10 | 0 | 0 de 3 | 61.00 s |
| 50 | 128 | 4 | 1.10 | 0 | 0 de 3 | 61.00 s |
| 100 | 64 | 4 | 1.10 | 0 | 0 de 3 | 61.00 s |
| 50 | 128 | 8 | 1.10 | 0 | 0 de 3 | 61.00 s |
| 100 | 64 | 8 | 1.10 | 0 | 0 de 3 | 61.00 s |
| 100 | 128 | 4 | 1.10 | 0 | 0 de 3 | 61.00 s |
| 100 | 128 | 8 | 1.10 | 0 | 0 de 3 | 61.00 s |
| 100 | 128 | 4 | 1.00 | 0 | 0 de 3 | 59.33 s |
| 50 | 64 | 1 | 1.00 | 0 | 0 de 3 | 61.00 s |
| 50 | 128 | 1 | 1.00 | 0 | 0 de 3 | 61.00 s |
| 100 | 64 | 1 | 1.00 | 0 | 0 de 3 | 61.00 s |
| 50 | 64 | 4 | 1.00 | 0 | 0 de 3 | 61.00 s |
| 100 | 128 | 1 | 1.00 | 0 | 0 de 3 | 61.00 s |
| 50 | 64 | 8 | 1.00 | 0 | 0 de 3 | 61.00 s |
| 50 | 128 | 4 | 1.00 | 0 | 0 de 3 | 61.00 s |
| 100 | 64 | 4 | 1.00 | 0 | 0 de 3 | 61.00 s |
| 50 | 128 | 8 | 1.00 | 0 | 0 de 3 | 61.00 s |
| 100 | 64 | 8 | 1.00 | 0 | 0 de 3 | 61.00 s |
| 100 | 128 | 8 | 1.00 | 0 | 0 de 3 | 61.00 s |
| 50 | 128 | 4 | 2.00 | 0 | 1 de 3 | 58.50 s |
| 50 | 128 | 8 | 2.00 | 0 | 1 de 3 | 58.50 s |
| 100 | 128 | 4 | 2.00 | 0 | 1 de 3 | 58.50 s |
| 100 | 128 | 8 | 2.00 | 0 | 1 de 3 | 58.50 s |
| 50 | 64 | 4 | 2.00 | 0 | 1 de 3 | 61.00 s |
| 50 | 64 | 8 | 2.00 | 0 | 1 de 3 | 61.00 s |
| 100 | 64 | 4 | 2.00 | 0 | 1 de 3 | 61.00 s |
| 100 | 64 | 8 | 2.00 | 0 | 1 de 3 | 61.00 s |
| 50 | 64 | 1 | 1.50 | 0 | 1 de 3 | 58.50 s |
| 50 | 128 | 1 | 1.50 | 0 | 1 de 3 | 58.50 s |
| 100 | 64 | 1 | 1.50 | 0 | 1 de 3 | 58.50 s |
| 50 | 64 | 4 | 1.50 | 0 | 1 de 3 | 58.50 s |
| 100 | 128 | 1 | 1.50 | 0 | 1 de 3 | 58.50 s |
| 50 | 64 | 8 | 1.50 | 0 | 1 de 3 | 58.50 s |
| 50 | 128 | 4 | 1.50 | 0 | 1 de 3 | 58.50 s |
| 100 | 64 | 4 | 1.50 | 0 | 1 de 3 | 58.50 s |
| 50 | 128 | 8 | 1.50 | 0 | 1 de 3 | 58.50 s |
| 100 | 64 | 8 | 1.50 | 0 | 1 de 3 | 58.50 s |
| 100 | 128 | 4 | 1.50 | 0 | 1 de 3 | 58.50 s |
| 50 | 64 | 1 | 1.25 | 0 | 1 de 3 | 58.50 s |
| 50 | 128 | 1 | 1.25 | 0 | 1 de 3 | 58.50 s |
| 100 | 64 | 1 | 1.25 | 0 | 1 de 3 | 58.50 s |
| 100 | 128 | 1 | 1.25 | 0 | 1 de 3 | 58.50 s |
| 50 | 64 | 1 | 1.10 | 0 | 1 de 3 | 58.50 s |
| 50 | 128 | 1 | 1.10 | 0 | 1 de 3 | 58.50 s |
| 100 | 64 | 1 | 1.10 | 0 | 1 de 3 | 58.50 s |
| 100 | 128 | 1 | 1.10 | 0 | 1 de 3 | 58.50 s |
| 50 | 64 | 1 | 2.00 | 0 | 3 de 3 | — s |
| 50 | 128 | 1 | 2.00 | 0 | 3 de 3 | — s |
| 100 | 64 | 1 | 2.00 | 0 | 3 de 3 | — s |
| 100 | 128 | 1 | 2.00 | 0 | 3 de 3 | — s |
