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

Con `autoescalado.habilitado` el Deployment no fija `replicas`: así un `helm upgrade` no devuelve a 2 un servicio que el HPA tiene en 5.
