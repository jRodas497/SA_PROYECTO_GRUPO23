# Detector de anomalías con Random Cut Forest (T21, T22)

Cada 5 segundos lee de Prometheus la latencia p95, la proporción de errores y el tráfico de cada servicio, y publica un puntaje. Cuando el puntaje pasa el umbral durante 30 segundos, Prometheus alerta. No necesita que alguien fije un límite por señal: aprende cómo se ve lo normal.

Usa la librería [Random Cut Forest de AWS](https://github.com/aws/random-cut-forest-by-aws) en Java. Por qué estos parámetros y este umbral: [ADR-022](../docs/adr/ADR-022-umbral-del-detector.md). Métricas y alertas: [`aplicacion.md`](../docs/aplicacion.md#métricas-del-detector).

## Cómo funciona

1. **Tres consultas por ciclo**, con las métricas gRPC que los servicios ya exponen y `rate()` de 1 minuto. Las sondas de salud no cuentan.
2. **Normalización.** Cada señal se expresa en desviaciones de su línea base; la latencia y el tráfico, en logaritmo. Hay una desviación mínima (10 % en latencia y tráfico, 1 punto en errores) para que una señal casi constante no dispare por nada.
3. **Puntaje.** El bosque dice qué tan aislado queda el punto. La contribución por señal dice cuál lo explica.
4. **Aprendizaje.** Aprende cada lectura normal. Las anómalas no, para no acostumbrarse a un incidente; si duran más de 30 minutos (360 lecturas), las toma como lo nuevo normal.

| Situación | Qué hace |
|---|---|
| El servicio tiene línea base en el modelo | Puntúa en cuanto llena la ventana: 8 lecturas, 40 segundos. Igual después de un hueco |
| No la tiene | Junta lecturas hasta llenar la muestra (`calentando`) y usa el umbral por defecto, **que no está calibrado para ese servicio** |
| Menos de 0,5 llamadas por segundo | No puntúa (`sin_trafico`) |
| Prometheus no responde | Puntaje `NaN`, que no alerta, y `/health` lo muestra. Lo cubre la alerta `DetectorSinDatos` |
| MLflow no responde al arrancar | Usa el modelo de la imagen; se ve en `ticketera_anomalia_modelo{version="empaquetado"}` |

El modelo actual solo tiene línea base de `pagos`, medida en un equipo local. **Hay que calibrarlo en GCP antes de confiar en sus alertas.**

## Configuración

| Variable | Por defecto | |
|---|---|---|
| `DETECTOR_PROMETHEUS` | el Prometheus de `observabilidad` | |
| `DETECTOR_SERVICIOS` | `monolito,inventario,pagos` | Valores de la etiqueta `servicio` |
| `DETECTOR_INTERVALO` | `5s` | El mismo paso con el que se calibró |
| `DETECTOR_TRAFICOMINIMO` | `0.5` | Llamadas por segundo |
| `MLFLOW_TRACKING_URI` | vacía | Sin ella usa el modelo de la imagen |
| `DETECTOR_ALIAS` | `produccion` | Versión que se carga |

## Pruebas

```bash
fase2/mvnw -f fase3/detector/pom.xml verify           # sin red ni contenedores
docker build -t ticketera-detector:local fase3/detector
```

La prueba del bosque usa una semilla fija: los mismos datos dan siempre el mismo puntaje.

## Calibrar

La calibración prueba hasta 90 combinaciones de árboles, muestra, ventana y margen; se salta las muestras que el entrenamiento no llena. El umbral es el puntaje más alto que dieron los datos normales, por el margen. Elige la combinación con menos falsas alarmas y después la que menos fallas omite; entre las que tardan casi lo mismo, la de más margen. Solo mira los episodios `calibracion`; los de `prueba` se miden al final.

**Repetir la que está en el repositorio.** Con los mismos datos y semilla genera el mismo archivo:

```bash
java -jar target/ticketera-detector-0.1.0.jar calibrar --datos=datos/local.json --salida=/tmp/calibracion
cmp /tmp/calibracion/modelo.json src/main/resources/modelo/modelo.json
```

**Medir otra vez en local** (70 minutos; el equipo no se debe suspender ni usar para otra cosa pesada). Hacen falta `ticketera-pagos:local`, construida con el Dockerfile de `fase2/servicios/pagos`, y `ticketera-detector:local`:

```bash
python3 experimento/experimento.py capturar --salida datos/local.json
python3 experimento/experimento.py en-vivo --salida ../docs/evidencias/aplicacion/detector/en-vivo   # 40 minutos
```

**En el clúster**, con tráfico constante de k6 durante toda la medición:

1. Dejar al menos 25 minutos normales para entrenar y 30 para validar, **con varios despliegues sin cambios en cada tramo** (`kubectl -n aplicacion rollout restart deploy/pagos`). Si el bosque no ve ninguno, tomará cada despliegue por una anomalía: así falló el primer intento (ADR-022). Después inyectar fallas de Pagos ([cómo](../docs/aplicacion.md#inyectar-una-falla)), con pausas de al menos 2 minutos, e incluir también uno o más despliegues sin falla. Anotar la hora Unix (`date +%s`) de cada inicio y fin.
2. Escribir `plan.json`. Prometheus todavía debe conservar esas horas:

   ```json
   {"origen": "gcp", "descripcion": "Clúster de la Fase 3, k6 a 20 rps", "paso": 5, "sloSegundos": "0.5", "sloObjetivo": 0.99,
    "entrenamiento": {"inicio": 0, "fin": 0}, "validacion": {"inicio": 0, "fin": 0},
    "episodios": [{"nombre": "latencia de 400 ms", "objetivo": "pagos", "conjunto": "calibracion", "falla": true, "inicio": 0, "fin": 0}],
    "lecturas": {}}
   ```

   `conjunto` es `calibracion` o `prueba`: reservar la mitad **antes** de ver resultados. Un despliegue sin falla lleva `"falla": false`. Se calibra cada servicio que aparezca en `objetivo`.
3. Lanzar [`calibrar-job.yaml`](calibrar-job.yaml), que trae las órdenes en su encabezado. Registra cada combinación en MLflow y crea una versión de `ticketera-detector-rcf`, sin alias.
4. Leer `informe.md` en la ejecución `elegido-…`. Si hay falsas alarmas en la parte reservada, no se usa: hace falta más tiempo normal, y repetir.
5. Ponerle el alias y reiniciar, porque el modelo se lee al arrancar:

   ```bash
   kubectl -n plataforma port-forward svc/mlflow 5000:5000 &
   curl -X POST -H 'Content-Type: application/json' http://127.0.0.1:5000/api/2.0/mlflow/registered-models/alias \
     -d '{"name": "ticketera-detector-rcf", "alias": "produccion", "version": "<n>"}'
   kubectl -n aplicacion rollout restart deploy/detector
   ```

Para volver al modelo anterior se mueve el alias a esa versión y se reinicia.

## Si algo no cuadra

| Síntoma | Dónde mirar |
|---|---|
| El puntaje es `NaN` | `ticketera_anomalia_lecturas_total` por `resultado` |
| Siempre `sin_datos` | Que el ServiceMonitor del servicio exista y ponga la etiqueta `servicio` |
| Alerta sin falla | `ticketera_anomalia_contribucion`. Si es `trafico`, cambió la carga: hay que calibrar con ella |
| Usa `empaquetado` y debería usar MLflow | El registro de arranque dice por qué |
