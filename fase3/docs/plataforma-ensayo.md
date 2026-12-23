# Ensayo de fallas en GCP (T15)

**Guion listo, ensayo pendiente.** Este documento dice qué fallas se provocan en el clúster de GCP, cómo se mide cada una y cómo se vuelve al estado del código. La tabla de resultados (sección 4) se llena con lo que se mida. Lo que no se midió queda vacío.

Reglas del ensayo:

- **Ventana autorizada.** El equipo acuerda la hora por escrito, nadie despliega durante el ensayo y no coincide con una calificación.
- **Solo estas fallas**, de a una, y cada una con su forma de restaurar.
- **Se restaura desde el código** (`terraform apply`, los playbooks), no con arreglos a mano que después nadie recuerda.
- **Sin datos reales:** usuarios y eventos de prueba del realm.

## Índice

1. [Qué se mide](#1-qué-se-mide)
2. [Antes de empezar](#2-antes-de-empezar)
3. [Escenarios](#3-escenarios)
4. [Resultados](#4-resultados)
5. [Después del ensayo](#5-después-del-ensayo)
6. [Si algo sale mal](#6-si-algo-sale-mal)

## 1. Qué se mide

En cada escenario se anotan, con hora UTC:

| Evento | Cuándo se marca |
|---|---|
| `falla` | Al ejecutar el comando que provoca la falla |
| `deteccion` | Con la primera señal: la sonda falla, un nodo pasa a `NotReady` o llega una alerta de Operación. La nota dice cuál fue |
| `diagnostico` | Cuando se sabe qué pasó, con `kubectl describe` y los eventos |
| `recuperacion` | Cuando el servicio vuelve a responder |
| `restauracion` | Cuando la infraestructura vuelve a ser la del código: nodo `Ready` y `terraform plan` sin cambios |

El script [`infra/ensayo/evidencia.sh`](../infra/ensayo/evidencia.sh) guarda todo en `docs/evidencias/plataforma/<fecha>-<escenario>/`. Solo lee: no apaga VMs, no borra nada y no aplica cambios. Esas acciones las hace una persona, con los comandos de abajo.

- **Limpieza de lo que guarda:**
  - tapa el id del proyecto, los correos, los tokens y las IP públicas, salvo la del borde, que ya va en el dominio;
  - con eso tampoco se ven las IP `/32` del equipo que aparecen en las reglas de firewall;
  - nunca pisa una evidencia anterior: cada foto lleva su propia etiqueta.
- **La sonda** pide una URL cada segundo y anota el código y el tiempo de respuesta:
  - **con la página** (`https://ticketera.<dominio>/`) mide Traefik y el cliente web;
  - **con un método** (`/ticketera.v1.CatalogoService/ListarEventos`) hace la misma llamada gRPC-Web que el navegador, sin token, y mide Traefik, Envoy y el servicio. Cuenta como respuesta que el servicio conteste, aunque sea `UNAUTHENTICATED` (16). `UNAVAILABLE` (14) significa que Envoy no tiene a quién mandar la llamada;
  - **no toca la base:** que la venta escribe se comprueba con compras desde el navegador durante la falla, anotando la hora y el resultado de cada una.
- **Los datos** se guardan con `datos` antes y después de cada falla que podría perderlos. Todo se lee dentro de los pods y sin escribir (PostgreSQL en una transacción de solo lectura):
  - reservas y órdenes por estado, y la auditoría de sobreventa de la Fase 2, que debe salir sin filas;
  - la replicación de PostgreSQL, las claves de Redis y el estado de su archivo de persistencia;
  - en Kafka, las particiones que no tienen todas sus réplicas en sincronía y el lag de cada grupo de consumidores;
  - en MLflow, los experimentos, los modelos registrados con sus alias y los archivos de artefactos.

  Si después hay menos reservas confirmadas que antes, o la auditoría devuelve filas, se perdieron datos. Los pods de un nodo que no está `Ready` se saltan y se anotan: un `kubectl exec` a ellos espera hasta vencerse.

## 2. Antes de empezar

Desde `fase3/`, con la sesión de `gcloud` del proyecto (sección 5 de [plataforma-iac.md](plataforma-iac.md#5-de-cero-a-la-url-pública)):

```bash
export KUBECONFIG=$PWD/infra/ansible/kubeconfig/plataforma.yaml
export PROYECTO=<id del proyecto>    # solo en la terminal: el script lo tapa en lo que guarda
export IP_BORDE=$(terraform -chdir=infra/terraform/produccion output -raw ip_borde)
export DOMINIO=$(terraform -chdir=infra/terraform/produccion output -raw dominio)
export SITIO=ticketera.$DOMINIO ZONA=us-central1-a
E=infra/ensayo/evidencia.sh
API=https://$SITIO/ticketera.v1.CatalogoService/ListarEventos

infra/borde/respaldo-tls.sh guardar  # antes de tocar el certificado

$E abrir base                        # punto de partida
$E plan base plan                    # debe decir "sin cambios"
$E foto base estado                  # 4 nodos Ready, PostgreSQL con primario y réplica en workers distintos
$E datos base datos                  # auditoría sin filas, Kafka sin particiones atrasadas
$E gcp base gcp
$E certificado base certificado "$SITIO"
```

Si el `plan` base no da "sin cambios", primero se aplica el código. Si no, la diferencia del ensayo se mezcla con otra.

Para cada escenario se abren 2 terminales con las mismas variables. En la segunda corren las sondas, que se cortan con Ctrl+C:

```bash
$E sonda <escenario> "https://$SITIO/"
$E sonda <escenario> "$API"
```

## 3. Escenarios

Distinguen los tres niveles que pide el enunciado: **pod** (3.1, 3.2 y 3.7), **almacenamiento** (3.3) y **nodo** (3.4 y 3.8). Después vienen el certificado (3.5) y el drift (3.6). Entre la 3.2, la 3.3, la 3.4 y la 3.7 se cubren las [pruebas de recuperación de T13](../infra/dependencias/README.md#pruebas-de-recuperación). Lo que se espera de cada falla está en [ADR-017](adr/ADR-017-topologia-y-alta-disponibilidad.md) y en la [tabla de dependencias](../infra/dependencias/README.md#qué-pasa-si-se-apaga-una-vm).

### 3.1 Pod: se borra un pod de la fachada

Se espera: la otra réplica atiende y la sonda de la API no falla, o falla una vez. El Deployment crea un pod nuevo.

```bash
$E abrir pod-fachada                 # y las dos sondas en la otra terminal
F=$(kubectl -n plataforma get pods -l app.kubernetes.io/name=fachada -o jsonpath='{.items[0].metadata.name}')
$E marcar pod-fachada falla "pod $F borrado"; kubectl -n plataforma delete pod "$F"
kubectl -n plataforma get pods -l app.kubernetes.io/name=fachada -w    # hasta 2/2 listos
$E marcar pod-fachada recuperacion "2 réplicas listas"
$E foto pod-fachada despues
$E resumen pod-fachada
```

### 3.2 Pod: se borra el primario de PostgreSQL

Se espera: el operador promueve la réplica. Mientras tanto, las escrituras fallan unos segundos. El pod borrado vuelve como réplica.

```bash
$E abrir pod-postgres
$E datos pod-postgres antes
P=$(kubectl -n datos get cluster postgres -o jsonpath='{.status.currentPrimary}')
$E marcar pod-postgres falla "primario $P borrado"; kubectl -n datos delete pod "$P"
kubectl -n datos get cluster postgres -w     # currentPrimary cambia
$E marcar pod-postgres recuperacion "primario nuevo; una compra desde el navegador escribe"
$E foto pod-postgres despues                 # el pod viejo, como réplica
$E datos pod-postgres despues                # ninguna reserva confirmada menos; auditoría sin filas
$E resumen pod-postgres
```

### 3.3 Almacenamiento: se pierde el volumen de una réplica de PostgreSQL

Se espera: el primario sigue escribiendo solo, y el operador crea una instancia nueva copiando al primario. Es el procedimiento de CloudNativePG para un disco perdido: borrar el PVC y el pod de esa instancia.

```bash
$E abrir disco-postgres
R=$(kubectl -n datos get pods -l cnpg.io/cluster=postgres,cnpg.io/instanceRole=replica -o jsonpath='{.items[0].metadata.name}')
$E foto disco-postgres antes
$E marcar disco-postgres falla "PVC y pod de la réplica $R borrados"
kubectl -n datos delete pvc/"$R" pod/"$R"
kubectl -n datos get pods -L cnpg.io/instanceRole -w    # aparece otra instancia, con otro número
$E marcar disco-postgres recuperacion "instancia nueva lista como réplica"
$E foto disco-postgres despues
$E datos disco-postgres despues              # la instancia nueva aparece en pg_stat_replication
$E resumen disco-postgres
```

### 3.4 Nodo: se apaga la VM del primario de PostgreSQL

Este escenario es la "máquina caída" del enunciado y prueba también la restauración desde el código. Se espera:

- **La venta sigue.** El balanceador deja de mandar tráfico a ese worker en unos 10 s. El nodo pasa a `NotReady` a los ~50 s, y el operador promueve la réplica: alrededor de un minuto sin escrituras.
- **Kafka** queda con 2 brokers. **Redis y MLflow** faltan si estaban en ese worker.
- **Con más de 5 minutos apagada,** Kubernetes recrea en otros workers los pods de los Deployment. Los que tienen volumen en esa VM esperan a que vuelva.
- **`terraform plan` muestra la VM** como diferencia (`desired_status: "TERMINATED" -> "RUNNING"`), y `terraform apply` la vuelve a encender.

```bash
$E abrir vm-caida                    # y las dos sondas en la otra terminal
$E foto vm-caida antes
$E datos vm-caida antes
P=$(kubectl -n datos get cluster postgres -o jsonpath='{.status.currentPrimary}')
W=$(kubectl -n datos get pod "$P" -o jsonpath='{.spec.nodeName}')
$E marcar vm-caida falla "stop de $W, worker del primario $P"
gcloud compute instances stop "$W" --zone "$ZONA"
$E marcar vm-caida vm-apagada "$W en TERMINATED"
$E gcp vm-caida durante-gcp          # Google la muestra TERMINATED
kubectl get nodes -w                 # NotReady
$E marcar vm-caida deteccion "<primera señal: sonda, NotReady o alerta>"
$E foto vm-caida durante
$E datos vm-caida durante            # Kafka: particiones con 2 de 3 réplicas en sincronía, y el lag
$E marcar vm-caida diagnostico "<qué se vio: primario nuevo, brokers, pods pendientes>"
# Compras desde el celular mientras tanto: $E marcar vm-caida compra "<hora y resultado>"
$E marcar vm-caida recuperacion "<la venta escribe otra vez>"

# Más de 5 minutos después, restaurar desde el código:
$E plan vm-caida drift               # hay diferencias: desired_status
terraform -chdir=infra/terraform/produccion apply   # una persona revisa el plan y confirma
kubectl get nodes -w                 # Ready
$E marcar vm-caida restauracion "VM encendida por terraform apply, nodo Ready"
$E foto vm-caida despues             # la instancia vieja vuelve como réplica
$E datos vm-caida despues            # reservas y auditoría como antes; Kafka sin particiones atrasadas
$E plan vm-caida plan-despues        # sin cambios
$E resumen vm-caida
```

Si el auxiliar apaga la VM desde la consola, el efecto es el mismo. El kubelet no drena los pods al apagarse: para Kubernetes es una caída.

### 3.5 Certificado: se borra el Secret del sitio

Se espera: Traefik sirve su certificado por defecto. La sonda falla, porque `curl` no confía en ese certificado. cert-manager pide uno nuevo en uno o dos minutos.

**Gasta una emisión de Let's Encrypt** (5 por semana para el mismo par de nombres): se hace una sola vez. Si no vuelve en 5 minutos, el plan B es el respaldo, que no gasta emisiones.

```bash
$E abrir tls                         # sonda de la página en la otra terminal
$E certificado tls antes "$SITIO"
$E marcar tls falla "Secret ticketera-tls borrado"; kubectl -n borde delete secret ticketera-tls
$E certificado tls durante "$SITIO"  # TRAEFIK DEFAULT CERT
kubectl -n borde get certificate ticketera-tls -w   # READY True
$E marcar tls recuperacion "certificado nuevo de Let's Encrypt"
$E certificado tls despues "$SITIO"  # emisor Let's Encrypt, serial nuevo
$E resumen tls
# Plan B: infra/borde/respaldo-tls.sh restaurar, y marcar "restaurado del respaldo"
```

### 3.6 Drift: el firewall cambiado a mano

Se espera: el cambio a una regla `t23-*` aparece en el plan y `apply` lo revierte. Una regla nueva no aparece en el plan, y solo se ve con `gcloud`.

No abre nada en la práctica: los workers no tienen IP pública, el balanceador solo reenvía el 80 y el 443, y la regla nueva solo admite `192.0.2.1`, una dirección de documentación.

```bash
$E abrir firewall
$E plan firewall antes               # sin cambios
$E marcar firewall falla "30090 agregado a t23-web a mano"
gcloud compute firewall-rules update t23-web --allow tcp:80,tcp:443,tcp:30090
$E plan firewall regla-cambiada      # hay diferencias en allow
terraform -chdir=infra/terraform/produccion apply
$E marcar firewall restauracion "apply devolvió t23-web a 80 y 443"

$E marcar firewall falla-2 "regla nueva t23-ensayo-manual"
gcloud compute firewall-rules create t23-ensayo-manual --network t23-red --direction INGRESS \
  --allow tcp:30090 --source-ranges 192.0.2.1/32 --target-tags t23-borde
$E plan firewall regla-nueva         # sin cambios: Terraform no la ve
$E gcp firewall reglas               # gcloud sí: t23-ensayo-manual
gcloud compute firewall-rules delete t23-ensayo-manual --quiet
$E marcar firewall restauracion-2 "regla manual borrada"
$E gcp firewall reglas-despues
$E resumen firewall
```

### 3.7 Pod: se borran Redis, MLflow y una réplica de PostgreSQL

Prueba la persistencia que pide T13: los tres guardan en un volumen y al volver deben tener lo mismo que antes. Se espera:

- **Redis** vuelve con las claves de su archivo de persistencia (AOF), menos las que vencieron mientras tanto. Guarda las marcas de idempotencia de los consumidores, que también se cuidan en PostgreSQL: un Redis vacío no duplica efectos, pero sería una pérdida de datos.
- **MLflow** vuelve con los mismos experimentos, modelos, alias y artefactos. Arrancar le toma hasta unos minutos. Mientras tanto, el detector no lo necesita, porque consulta MLflow solo al arrancar.
- **La réplica de PostgreSQL** vuelve con su volumen y se pone al día con el primario. El primario sigue escribiendo.

```bash
$E abrir persistencia
$E datos persistencia antes
R=$(kubectl -n datos get pods -l cnpg.io/cluster=postgres,cnpg.io/instanceRole=replica -o jsonpath='{.items[0].metadata.name}')
$E marcar persistencia falla "pods redis-0, mlflow y la réplica $R borrados"
kubectl -n datos delete pod redis-0 "$R"
kubectl -n plataforma delete pod -l app.kubernetes.io/name=mlflow
kubectl -n datos get pods -w                                        # redis-0 y la réplica, listos otra vez
kubectl -n plataforma get pods -l app.kubernetes.io/name=mlflow -w  # 1/1
$E marcar persistencia recuperacion "Redis, MLflow y la réplica listos"
$E datos persistencia despues        # mismos experimentos, modelos y artefactos; réplica en streaming
$E resumen persistencia
```

### 3.8 Opcional: se apaga el control

Solo si sobra tiempo y el equipo está de acuerdo. Se espera:

- lo que corre sigue atendiendo, y las dos sondas no deberían fallar;
- no hay `kubectl` (la foto anota que el API no responde), no se reprograman pods y no hay failover de PostgreSQL.

```bash
$E abrir control-apagado
$E marcar control-apagado falla "stop de t23-cp"
gcloud compute instances stop t23-cp --zone "$ZONA"
$E foto control-apagado durante      # anota que el API no responde
$E plan control-apagado drift
terraform -chdir=infra/terraform/produccion apply
kubectl get nodes                    # vuelve a responder, 4 nodos Ready
$E marcar control-apagado restauracion "control encendido por terraform apply"
$E foto control-apagado despues
$E resumen control-apagado
```

## 4. Resultados

Cada fila sale de `resumen.md` en la carpeta del escenario. Los segundos se cuentan desde la falla. Donde hay `datos`, la columna de evidencia también dice si se perdió algo comparando el archivo de antes con el de después.

| Escenario | Detección | Recuperación | Restauración | Fallas de la sonda (página / API) | Compras durante la falla | Evidencia |
|---|---|---|---|---|---|---|
| 3.1 Pod de la fachada | | | — | | — | |
| 3.2 Primario de PostgreSQL | | | — | | | |
| 3.3 Volumen de una réplica | | | — | | | |
| 3.4 VM del primario | | | | | | |
| 3.5 Secret del certificado | | | — | | — | |
| 3.6 Firewall | — | — | | — | — | |
| 3.7 Redis, MLflow y réplica | | | — | | — | |
| 3.8 Control apagado | | — | | | | |

## 5. Después del ensayo

1. **Revisar la evidencia antes del commit.** Esta comprobación debe salir vacía; si algo aparece, se tapa a mano:
   ```bash
   grep -rlE -e "$PROYECTO" -e '[[:alnum:]._%+-]+@[[:alnum:]-]+\.[[:alpha:].]+' docs/evidencias/plataforma/
   ```
2. **Llevar los resultados:**
   - a la sección 4 de este documento;
   - a la columna "Probado" de [plataforma-iac.md](plataforma-iac.md#4-límites-de-la-alta-disponibilidad);
   - al estado de [ADR-017](adr/ADR-017-topologia-y-alta-disponibilidad.md), que pasa a aceptado solo con lo que se probó.
3. **Consumo:** captura de *Facturación → Informes* del día del ensayo, con los mismos cuidados de la [sección 10 de plataforma-iac.md](plataforma-iac.md#10-captura-de-créditos). Se guarda en `docs/evidencias/plataforma/consumo-AAAAMMDD.png`.
4. **Apagar** si no sigue otra sesión: `terraform -chdir=infra/terraform/produccion apply -var encendido=false`.

## 6. Si algo sale mal

| Situación | Qué hacer |
|---|---|
| Una VM no vuelve con `apply` | `gcloud compute instances describe <vm> --zone $ZONA` para ver el estado; `gcloud compute instances start` y después `plan` para confirmar que no quedó diferencia |
| El nodo volvió pero no está `Ready` | `kubectl describe node`; por SSH, `journalctl -u kubelet`. Volver a correr `sitio.yml` deja el nodo como dice el código |
| PostgreSQL sin primario | `kubectl -n datos describe cluster postgres`. Si las dos instancias se perdieron, no hay respaldo fuera del clúster: se recrea con `dependencias.yml` y los datos se pierden (límite de [ADR-017](adr/ADR-017-topologia-y-alta-disponibilidad.md)) |
| Sin certificado después de 5 minutos | `infra/borde/respaldo-tls.sh restaurar` |
| El `apply` quiere cambiar algo que no se tocó | No confirmar. Revisar quién cambió qué antes de seguir |
