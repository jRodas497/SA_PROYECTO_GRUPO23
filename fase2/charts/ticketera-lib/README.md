# ticketera-lib

Librería Helm que comparten los charts `monolito`, `inventario`, `pagos` y `fachada`. Un chart de servicio la declara como dependencia y crea todos sus recursos con una sola línea:

```yaml
{{ include "ticketera-lib.todo" . }}
```

Una librería no trae valores propios: cada chart declara todos los suyos. [`../monolito/values.yaml`](../monolito/values.yaml) sirve de referencia comentada para un servicio gRPC y [`../fachada/values.yaml`](../fachada/values.yaml) para un componente con sondas HTTP. El contrato completo (puertos, Secrets, métricas) está en [`docs/acuerdos-infra.md`](../../docs/acuerdos-infra.md).

| Plantilla (`define`) | Recurso | Se crea si |
|---|---|---|
| `ticketera-lib.deployment` | Deployment | siempre |
| `ticketera-lib.service` | Service `ClusterIP` y Service headless `<nombre>-pods` | siempre |
| `ticketera-lib.configmap` | ConfigMap `<nombre>-entorno` con `entorno` | `entorno` no está vacío |
| `ticketera-lib.pdb` | PodDisruptionBudget | `pdb.habilitado` |
| `ticketera-lib.hpa` | HorizontalPodAutoscaler | `autoescalado.habilitado` |
| `ticketera-lib.servicemonitor` | ServiceMonitor | `metricas.serviceMonitor` y el clúster tiene la API `monitoring.coreos.com/v1` |
| `ticketera-lib.networkpolicy` | NetworkPolicy | `politicaRed.habilitada` |
| `ticketera-lib.serviceaccount` | ServiceAccount sin token montado | siempre |
| `ticketera-lib.trabajos` | un Job por entrada de `trabajos`, como hook de Helm | `trabajos.<clave>.habilitado` |

Con `autoescalado.habilitado` el Deployment no fija `replicas`: así un `helm upgrade` no devuelve a 2 un servicio que el HPA tiene en 5.

Con `segundosListo` (opcional) el Deployment fija `minReadySeconds`: un pod nuevo tiene que llevar ese tiempo listo antes de que se retire uno viejo. Pagos usa 30 s porque sus clientes vuelven a consultar el DNS del Service headless cada 30 s; sin la espera, un despliegue rápido los dejaba solo con direcciones de pods ya retirados.

Con `replicas: 0` y `autoescalado.habilitado: false` el servicio queda instalado sin réplicas, como lo pide un corte antes de copiar los datos. Si `replicas` no está definido, toma 2.

## Puertos adicionales

Un servicio con más de un puerto gRPC (Inventario: público 9090 e interno 9091) los declara en `puertosAdicionales`. Cada uno aparece en el contenedor, en el Service `ClusterIP` y en el headless, y con `politicaRed.habilitada` lleva su propia regla de entrada: un puerto interno no hereda los orígenes del público.

```yaml
puertosAdicionales:
  - nombre: grpc-interno        # máximo 15 caracteres; es el nombre del puerto en el Service
    puerto: 9091
    permitirDesde:              # obligatorio si politicaRed.habilitada
      - podSelector:
          matchLabels:
            app.kubernetes.io/name: monolito
```

Las sondas siguen apuntando al puerto `grpc` (`puertos.grpc`).

## Trabajos (Jobs)

Cada entrada de `trabajos` crea un Job con la misma imagen del servicio y otros argumentos, como hook de Helm:

```yaml
trabajos:
  migrar:
    habilitado: true
    hook: pre-install,pre-upgrade   # obligatorio
    pesoHook: -5                    # orden entre hooks del mismo momento
    argumentos: ["migrar"]          # obligatorio
    reintentos: 6                   # backoffLimit; la espera entre intentos crece sola
    plazoSegundos: 600              # activeDeadlineSeconds
    entorno:                        # se suma a `entorno` del chart y tiene prioridad
      TICKETERA_INVENTARIO_BD_TIEMPO_CONEXION_MS: "10000"
    recursos: {}                    # si se omite, usa `recursos` del chart
```

- **Dependencias previas:** un hook `pre-install` corre antes que el resto del chart. Por eso el Job usa la cuenta `default` sin token y recibe `entorno` en línea, no por el ConfigMap `<nombre>-entorno`. Sí puede leer `entornoDesdeConfigMaps` y `secretos`, porque Plataforma los crea antes de instalar cualquier chart.
- **Etiquetas:** los pods del Job no llevan las etiquetas de selección del servicio, así que ni los Services ni el PDB los cuentan.
- **Limpieza:** un Job exitoso se borra solo. Uno fallido se queda para poder leer su log con `kubectl logs job/<nombre>-<clave>`, y se reemplaza en el siguiente `helm upgrade`.
