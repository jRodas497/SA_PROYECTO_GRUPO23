# Detector en vivo: inyección, alerta y SLO

Medido en un solo equipo, no en GCP. SLO provisional: 99% de las llamadas correctas y en menos de 0.5 s. Segundos desde la inyección, con resolución de 5 s.

| Episodio | Puntaje sobre el umbral | Alerta activa en Prometheus | SLI fuera del objetivo | Se agota el presupuesto de 1 h | p95 máximo | Errores máximos |
|---|---|---|---|---|---|---|
| latencia de 300 ms | 35 s | 70 s | no | no | 481 ms | 0.0% |
| despliegue sin falla | 22 s | 57 s | no | no | 5 ms | 0.0% |
| 15 % de fallas | 39 s | 74 s | 34 s | no | 5 ms | 11.0% |
| otro despliegue sin falla | no | no | no | no | 5 ms | 0.0% |
| latencia de 800 ms | 3 s | 18 s | 38 s | 143 s | 962 ms | 0.0% |

Alertas fuera de una falla (falsas): 2.
