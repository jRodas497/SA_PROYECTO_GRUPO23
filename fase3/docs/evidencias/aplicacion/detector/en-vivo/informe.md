# Detector en vivo: inyección, alerta y SLO

Medido en un solo equipo, no en GCP. SLO provisional: 99% de las llamadas correctas y en menos de 0.5 s. Segundos desde la inyección, con resolución de 5 s.

| Episodio | Puntaje sobre el umbral | Alerta activa en Prometheus | SLI fuera del objetivo | Se agota el presupuesto de 1 h | p95 máximo | Errores máximos |
|---|---|---|---|---|---|---|
| latencia de 250 ms | 45 s | 85 s | no | no | 481 ms | 0.0% |
| despliegue sin falla | no | no | no | no | 5 ms | 0.0% |
| 12 % de fallas | 49 s | 89 s | 24 s | no | 5 ms | 9.1% |
| otro despliegue sin falla | no | no | no | no | 5 ms | 0.0% |
| latencia de 600 ms | 38 s | 78 s | 28 s | 108 s | 962 ms | 0.0% |
| 40 % de fallas | 55 s | 95 s | 30 s | 170 s | 5 ms | 28.9% |

Alertas fuera de una falla (falsas): 0.
