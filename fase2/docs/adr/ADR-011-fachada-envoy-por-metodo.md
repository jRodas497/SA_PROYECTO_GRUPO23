# ADR-011: Fachada Strangler Fig con Envoy y ruteo por método

- **Estado:** aceptado (revisado por el equipo el 2026-12-19). Propuesto por Plataforma (T22) el 2026-12-15.
- **Fecha:** 2026-12-15
- **Relacionado:** ADR-004 (módulos a extraer), contrato de Pagos §2, [`acuerdos-infra.md`](../acuerdos-infra.md) §11.

## Contexto

El enunciado pide un punto de entrada que decida, **método por método**, si una llamada gRPC va al monolito o al servicio extraído, sin que el cliente cambie sus contratos. Además pide que la entrada rechace o encole peticiones cuando el sistema se satura (backpressure).

En gRPC el método viaja en la ruta HTTP/2 (`/ticketera.v1.InventarioService/ReservarAsiento`), así que la decisión es un ruteo por ruta exacta. Con HTTP/2 hay una trampa: un Service `ClusterIP` balancea **conexiones**, no llamadas, y un cliente gRPC abre una sola conexión larga. Las réplicas nuevas que cree el HPA no recibirían tráfico.

## Alternativas

| | Ingress-NGINX con `backend-protocol: GRPC` | Gateway API (`GRPCRoute`) | **Envoy propio** |
|---|---|---|---|
| Ruta por método | Sí, una regla por ruta | Sí, nativo | **Sí, `match.path` + `grpc: {}`** |
| Balanceo por llamada entre réplicas | Sí | Depende de la implementación | **Sí, `STRICT_DNS` sobre el Service headless** |
| Backpressure configurable | Limitado (rate limit por IP) | Depende de la implementación | **Circuit breakers por destino: rechazo inmediato con `UNAVAILABLE`** |
| Componentes extra | Controlador de Ingress | Controlador e instalación de CRD | **Ninguno: un Deployment** |
| Probarlo sin clúster | No | No | **Sí, el mismo binario en Docker** |

## Decisión

**Envoy 1.40 (imagen distroless) como Deployment propio**, chart `charts/fachada`, publicado por NodePort 30090.

- **Ruteo:** una entrada por cada método público de la Fase 1 en `values.yaml`. El destino de cada método es `monolito` o `inventario`. `PagosService` y cualquier método no listado no tienen ruta: Envoy responde `UNIMPLEMENTED` sin llegar a ningún backend.
- **Balanceo:** cada destino resuelve el Service headless `<servicio>-pods`, que devuelve una IP por pod listo; Envoy reparte cada llamada (`ROUND_ROBIN`), refresca el DNS cada 5 s y además hace chequeo de salud gRPC activo (`readiness`) y detección de atípicos (5 errores seguidos expulsan un pod 15 s).
- **Plazos:** cada ruta tiene un plazo máximo (5 s; 2 s para salud) y respeta el deadline más corto que mande el cliente (`grpc-timeout`). La fachada **no reintenta**: los reintentos solo son seguros sobre operaciones idempotentes y eso lo decide el código de cada llamador (T05).
- **Backpressure:** por destino, como máximo 512 llamadas en curso y 256 pendientes; lo que exceda se rechaza al instante con `UNAVAILABLE` (bandera `UO` en el registro, contador `envoy_cluster_upstream_rq_pending_overflow`). Límite global de 10 000 conexiones entrantes. Valores a ajustar con la prueba piloto.
- **Seguridad:** la administración de Envoy escucha solo en `127.0.0.1`. Un segundo listener (9902) expone únicamente `/ready` (sondas) y `/stats/prometheus` (métricas). El registro de acceso no incluye `authorization`. La autenticación sigue en cada servicio, como en la Fase 1.

### Corte y rollback de un método

```bash
# Corte de Inventario (lo coordina T03 con el escritor único ya en el servicio)
helm -n plataforma upgrade fachada charts/fachada --reuse-values \
  --set rutas.reservarAsiento.destino=inventario --set rutas.obtenerDisponibilidad.destino=inventario --wait
# Rollback del ruteo
helm -n plataforma rollback fachada 0 --wait
```

El cambio reinicia los pods de Envoy de a uno (`maxUnavailable: 0`, PDB), así que la entrada nunca queda sin réplicas.

**Pausa de un método.** Además de los destinos reales, una ruta acepta el destino reservado `rechazar`: Envoy contesta él mismo `UNAVAILABLE` (respuesta gRPC de solo cabeceras) sin llamar a ningún servicio, y el cliente puede reintentar. El corte de Inventario lo usa para que nadie reserve mientras se copian los datos. Un método pausado no crea un cluster en Envoy.

Como el corte deja dos revisiones seguidas de la fachada (la pausa y el destino nuevo), `helm rollback fachada 0` vuelve a la **pausa**, no al monolito. Para volver al monolito se fija el destino con `--set`, como en el rollback de [infra/datos/postgres/corte/README.md](../../infra/datos/postgres/corte/README.md).

**El rollback del ruteo no revierte datos.** Después de que Inventario escribió en su base, volver al monolito exige devolverle esas filas y restaurar sus permisos (`corte.sh inventario restaurar`) **antes** de mover la ruta; si no, el monolito vendería sobre datos viejos. El orden exacto está en [infra/datos/postgres/corte/README.md](../../infra/datos/postgres/corte/README.md), con los scripts de datos de T03. Nunca se enruta la escritura de una misma entidad a las dos bases a la vez.

## Consecuencias

- **Positivas:** el cliente no cambia (solo la dirección); el corte y su reversión son un `helm upgrade`/`rollback` auditable en el historial de Helm; las réplicas nuevas del HPA reciben tráfico desde el primer refresco de DNS; la saturación se ve en Grafana y en el registro de acceso.
- **Negativas:** un componente más que operar (dos réplicas, PDB, HPA); un cambio de rutas reinicia Envoy (sin corte por el rolling update, pero no es instantáneo); el NodePort expone gRPC sin TLS, aceptable en esta fase solo porque el firewall limita el puerto a las IP del equipo.

## Verificación

`pruebas/plataforma/probar_fachada.sh` renderiza el chart real con Helm, arranca Envoy con las mismas restricciones del pod (usuario 65532, raíz de solo lectura, sin capacidades) y dos backends simulados, y comprueba: ruteo de cada método, corte y rollback de los métodos de Inventario, que `PagosService` y un método inventado no llegan a ningún backend, que la administración no está expuesta y que el exceso de llamadas se rechaza en milisegundos con `UNAVAILABLE`. Resultado en `docs/evidencias/plataforma/fachada-*.txt`.

En el clúster de GCP, la fachada atendió con los servicios reales la compra completa ([evidencia](../evidencias/flujo/flujo-gcp-20261218T231434Z.txt)), las ventas flash y el drain de un worker ([documento técnico, sección 14](../README.md#venta-flash)). La redistribución de llamadas hacia las réplicas nuevas del HPA no se midió por separado: en la venta flash casi ninguna réplica nueva llegó a estar lista, por falta de CPU en los workers. En el intento 2 del drain, las dos réplicas de la fachada estaban en el mismo worker y la fachada se quedó sin réplicas listas unos segundos. La causa y la corrección están en el [runbook, sección 2](../runbook/README.md#2-nodo-drenado).
