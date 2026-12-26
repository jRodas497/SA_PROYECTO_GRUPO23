# Calibración del detector Random Cut Forest

Datos: **local**. Servicio de Pagos real en un solo equipo, con PostgreSQL y Prometheus reales, carga de k6 y fallas inyectadas con PAGOS_LATENCIA y PAGOS_FALLAS_PORCENTAJE. El entrenamiento tiene un hueco de unos 12 minutos porque el equipo se suspendió. No es evidencia de producción: en GCP hay que calibrar otra vez.

## Modelo elegido

| Parámetro | Valor |
|---|---|
| Árboles | 100 |
| Muestra por árbol | 128 |
| Ventana | 1 lecturas de 5 s |
| Margen sobre lo normal | 1.10 |
| Umbral de pagos | 1.12 |
| Semilla | 23 |

Sobre 0.29 h de datos normales que el bosque no usó para entrenar: 0 falsas alarmas en la parte de calibración y 0 en la reservada. El 9.62 % de las lecturas sueltas pasa el umbral.

## Episodios

Segundos desde la inyección. Alarma: 6 lecturas seguidas sobre el umbral. SLI: más de 1.00 % de llamadas malas (error o más de 0.5 s). Presupuesto: se agota el de una hora.

| Episodio | Conjunto | Puntaje máximo | Alarma | SLI | Presupuesto | Resultado |
|---|---|---|---|---|---|---|
| latencia de 100 ms | calibracion | 6.70 | 45 s | — | — | detectado; el presupuesto no se agotó |
| 5 % de fallas | calibracion | 5.04 | 52 s | 27 s | — | detectado; el presupuesto no se agotó |
| despliegue sin falla (1) | calibracion | 1.26 | — | — | — | control sin alarma |
| latencia de 400 ms | calibracion | 6.75 | 56 s | — | — | detectado; el presupuesto no se agotó |
| 30 % de fallas | calibracion | 6.56 | 48 s | 33 s | — | detectado; el presupuesto no se agotó |
| latencia de 200 ms | prueba | 6.70 | 60 s | — | — | detectado; el presupuesto no se agotó |
| 10 % de fallas | prueba | 5.71 | 62 s | 37 s | — | detectado; el presupuesto no se agotó |
| despliegue sin falla (2) | prueba | 3.41 | — | — | — | control sin alarma |
| latencia de 700 ms | prueba | 6.78 | 46 s | 26 s | — | detectado; el presupuesto no se agotó |
| latencia de 50 ms | prueba | 6.63 | 53 s | — | — | detectado; el presupuesto no se agotó |

## Combinaciones probadas

| Árboles | Muestra | Ventana | Margen | Falsas alarmas | Omitidos (calibración) | Demora media |
|---|---|---|---|---|---|---|
| 100 | 128 | 1 | 1.10 | 0 | 0 de 4 | 50.25 s |
| 50 | 64 | 1 | 1.25 | 0 | 0 de 4 | 51.50 s |
| 50 | 128 | 1 | 1.25 | 0 | 0 de 4 | 51.50 s |
| 100 | 64 | 1 | 1.25 | 0 | 0 de 4 | 51.50 s |
| 50 | 64 | 4 | 1.25 | 0 | 0 de 4 | 51.50 s |
| 50 | 256 | 1 | 1.25 | 0 | 0 de 4 | 51.50 s |
| 100 | 128 | 1 | 1.25 | 0 | 0 de 4 | 51.50 s |
| 100 | 64 | 4 | 1.25 | 0 | 0 de 4 | 51.50 s |
| 100 | 256 | 1 | 1.25 | 0 | 0 de 4 | 51.50 s |
| 50 | 64 | 8 | 1.25 | 0 | 0 de 4 | 54.00 s |
| 50 | 256 | 4 | 1.10 | 1 | 0 de 4 | 41.50 s |
| 100 | 256 | 4 | 1.10 | 1 | 0 de 4 | 41.50 s |
| 50 | 128 | 4 | 1.10 | 1 | 0 de 4 | 44.00 s |
| 50 | 256 | 4 | 1.25 | 1 | 0 de 4 | 44.00 s |
| 100 | 128 | 4 | 1.10 | 1 | 0 de 4 | 44.00 s |
| 100 | 256 | 4 | 1.25 | 1 | 0 de 4 | 44.00 s |
| 50 | 64 | 4 | 1.10 | 1 | 0 de 4 | 46.50 s |
| 50 | 128 | 4 | 1.25 | 1 | 0 de 4 | 46.50 s |
| 100 | 64 | 4 | 1.10 | 1 | 0 de 4 | 46.50 s |
| 100 | 128 | 4 | 1.25 | 1 | 0 de 4 | 46.50 s |
| 50 | 128 | 1 | 1.10 | 1 | 0 de 4 | 50.25 s |
| 50 | 64 | 8 | 1.10 | 1 | 0 de 4 | 51.50 s |
| 50 | 128 | 8 | 1.25 | 1 | 0 de 4 | 51.50 s |
| 100 | 128 | 8 | 1.25 | 1 | 0 de 4 | 51.50 s |
| 100 | 64 | 8 | 1.25 | 1 | 0 de 4 | 52.75 s |
| 50 | 256 | 4 | 1.00 | 2 | 0 de 4 | 37.75 s |
| 50 | 128 | 8 | 1.00 | 2 | 0 de 4 | 44.00 s |
| 50 | 256 | 8 | 1.10 | 2 | 0 de 4 | 45.25 s |
| 100 | 256 | 8 | 1.10 | 2 | 0 de 4 | 45.25 s |
| 50 | 128 | 8 | 1.10 | 2 | 0 de 4 | 47.75 s |
| 100 | 64 | 8 | 1.00 | 2 | 0 de 4 | 47.75 s |
| 100 | 128 | 8 | 1.10 | 2 | 0 de 4 | 47.75 s |
| 50 | 64 | 8 | 1.00 | 2 | 0 de 4 | 49.00 s |
| 100 | 256 | 8 | 1.25 | 2 | 0 de 4 | 49.00 s |
| 100 | 64 | 8 | 1.10 | 2 | 0 de 4 | 50.25 s |
| 50 | 256 | 8 | 1.25 | 2 | 0 de 4 | 50.25 s |
| 50 | 64 | 4 | 1.00 | 3 | 0 de 4 | 41.50 s |
| 100 | 128 | 4 | 1.00 | 3 | 0 de 4 | 41.50 s |
| 100 | 256 | 4 | 1.00 | 3 | 0 de 4 | 41.50 s |
| 100 | 128 | 8 | 1.00 | 3 | 0 de 4 | 42.75 s |
| 100 | 256 | 8 | 1.00 | 3 | 0 de 4 | 42.75 s |
| 50 | 128 | 4 | 1.00 | 3 | 0 de 4 | 44.00 s |
| 50 | 256 | 8 | 1.00 | 3 | 0 de 4 | 44.00 s |
| 100 | 64 | 1 | 1.10 | 3 | 0 de 4 | 47.75 s |
| 50 | 256 | 1 | 1.00 | 3 | 0 de 4 | 47.75 s |
| 50 | 64 | 1 | 1.10 | 3 | 0 de 4 | 49.00 s |
| 50 | 128 | 1 | 1.00 | 3 | 0 de 4 | 49.00 s |
| 100 | 256 | 1 | 1.10 | 3 | 0 de 4 | 50.25 s |
| 100 | 64 | 4 | 1.00 | 4 | 0 de 4 | 41.50 s |
| 50 | 64 | 1 | 1.00 | 4 | 0 de 4 | 47.75 s |
| 100 | 64 | 1 | 1.00 | 4 | 0 de 4 | 47.75 s |
| 50 | 256 | 1 | 1.10 | 4 | 0 de 4 | 50.25 s |
| 100 | 128 | 1 | 1.00 | 4 | 0 de 4 | 50.25 s |
| 100 | 256 | 1 | 1.00 | 5 | 0 de 4 | 45.25 s |
