# ADR-016: Entrada pública: balanceador de red de paso y Traefik en cada worker

- **Estado:** propuesto por Plataforma (T09, T10, T14, T16). Ensayado en un clúster local; falta el balanceador real con tres workers en GCP (T15).
- **Fecha:** 2026-12-23
- **Relacionado:** ADR-015 (dominio y TLS), ADR-011 (fachada por método), ADR-021 (gRPC-Web), [`plataforma-gcp.md`](../plataforma-gcp.md) §5 y §6, [`borde/README.md`](../../infra/borde/README.md).

## Contexto

En la Fase 2, la fachada Envoy y Keycloak se publicaban por NodePort (30090 y 30180), en la IP de un nodo y sin TLS. En la Fase 3 el celular entra por internet con HTTPS en el 443. En la calificación se apaga una VM, y la venta tiene que seguir.

Restricciones:

- Un balanceador de red **de paso** no traduce puertos: el paquete llega al nodo con el mismo puerto de destino (80 o 443). Los NodePorts van de 30000 a 32767, así que no sirven detrás de él.
- La prueba gratuita limita a 8 vCPU, y el borde no puede quitarle CPU a las aplicaciones.
- Ingress NGINX de la comunidad se retiró en marzo de 2026 y ya no recibe parches de seguridad.

## Alternativas

**Cómo entra el tráfico a la VPC**

| | **Balanceador de red de paso (target pool) a los tres workers** | Balanceador de aplicaciones de Google | DNS a la IP de un worker |
|---|---|---|---|
| Se apaga un worker | El health check lo saca en unos 10 s | Igual | La URL deja de responder |
| Dónde termina el TLS | En el clúster (Traefik): el certificado se ve con `kubectl` | En Google: hacen falta proxy, mapa de URL, servicio de backend y grupos de instancias | En el clúster |
| Recursos en Terraform | IP, health check, target pool y regla de reenvío | Varios más, y otro tipo de certificado (ADR-015) | Ninguno |
| IP del cliente | Llega tal cual | Llega en un encabezado | Llega tal cual |

**Controlador de Ingress**

| | **Traefik** | Ingress NGINX | Envoy Gateway (Gateway API) |
|---|---|---|---|
| Mantenimiento | Activo | Retirado en marzo de 2026 | Activo |
| Ruteo por host y ruta, redirección y certificado por defecto | Con Ingress y sus propios recursos | Con Ingress | Con Gateway API |
| Lo que agrega | Un chart | — | Un chart, los CRD de Gateway API y un Envoy más, que se confunde con la fachada |

**Cómo escucha Traefik en el nodo**

| | **hostPort (80→8000, 443→8443)** | hostNetwork |
|---|---|---|
| Privilegios | Traefik corre sin root en 8000 y 8443; el nodo traduce el puerto (plugin portmap de Calico) | Escuchar en 80 y 443 en la red del nodo exige root o capacidades en el binario |
| Puertos del nodo | Solo los declarados | Todos los del pod: el 9100 de métricas choca con node-exporter |

## Decisión

**Un balanceador de red de paso con la IP estática `t23-ip-borde` y los tres workers, y Traefik como DaemonSet en los workers, con hostPort.**

- **Terraform** crea la regla de reenvío `t23-web` (TCP 80 y 443), el target pool `t23-borde` con los workers y el health check `t23-salud-borde`: `GET :8080/ping` cada 5 s, y dos fallas seguidas sacan al worker. El firewall abre 80 y 443 a internet y 8080 solo a los rangos de los health checks de Google, siempre hacia la etiqueta `t23-borde`, que solo llevan los workers.
- **Traefik 43.3.1** (Traefik v3.8.2), uno por worker. El rollout reemplaza de a un pod (`maxUnavailable: 1`, `maxSurge: 0`), porque dos pods de Traefik no caben en el mismo nodo: piden los mismos puertos.
- **Rutas** (las de [`borde_rutas`](../../infra/ansible/roles/borde/defaults/main.yml)): `ticketera.<dominio>` manda `/ticketera.v1.*Service` a la fachada Envoy y el resto al cliente web; `auth.<dominio>` publica solo `/realms` y `/resources` de Keycloak. La consola de Keycloak, Grafana, Jenkins y MLflow no se publican: se usan con `kubectl port-forward`.
- **El nodo de control no recibe tráfico público:** no lleva la etiqueta `t23-borde` ni está en el target pool.

## Consecuencias

- **Positivas:** la entrada sobrevive al apagado de un worker; el TLS y su diagnóstico quedan dentro del clúster; pocos recursos de GCP; ningún NodePort abierto a internet.
- **Negativas:** tres pods de Traefik (50m y 64 MiB cada uno); los puertos 80 y 443 de cada worker quedan tomados por Traefik; el health check del target pool es del tipo antiguo de GCP (solo HTTP), y por eso Traefik expone `/ping` en el 8080. Si se apagan los tres workers, no hay sitio.
- **Las conexiones abiertas contra el worker que se apaga se cortan.** Las siguientes peticiones van a los otros workers.

## Verificación

- **Pruebas sin nube:** `terraform test` revisa que solo 80 y 443 estén abiertos a internet, que el 8080 solo acepte los rangos de Google y que el target pool tenga los workers ([`terraform/README.md`](../../infra/terraform/README.md)).
- **Ensayo local (21/12/2026)** en kind: un Traefik por worker y ninguno en el control; HTTP redirige a HTTPS; `/ping` responde 200; la segunda corrida de `borde.yml` termina sin cambios ([`borde/README.md`](../../infra/borde/README.md#pruebas)).
- **Falta en GCP (T15):** el balanceador real con tres workers, el tiempo hasta que saca a un worker apagado y la compra desde un celular mientras tanto.
