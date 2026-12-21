# Terraform de producción (T10)

Crea en Google Cloud todo lo que la Fase 2 hizo a mano: red, firewall, IP estáticas, balanceador del borde y las VMs del clúster. El diseño y sus razones están en [`docs/plataforma-gcp.md`](../../docs/plataforma-gcp.md).

| Carpeta | Qué crea | Estado |
|---|---|---|
| [`estado/`](estado) | APIs del proyecto y el bucket del estado remoto (versionado, sin acceso público) | Local, en `estado/terraform.tfstate` (fuera de Git) |
| [`produccion/`](produccion) | VPC `t23-red`, subred, Cloud NAT, reglas de firewall, IP `t23-ip-borde` y `t23-ip-control`, balanceador y VMs | En el bucket, prefijo `produccion`, con bloqueo |

## Requisitos

- Terraform 1.9 o más nuevo (probado con 1.17.3) y el proveedor `hashicorp/google` 8.12. Las versiones exactas quedan en `.terraform.lock.hcl`.
- Credenciales de la cuenta propia de quien aplica: `gcloud auth application-default login`. También sirve Cloud Shell, que ya trae `gcloud` y `terraform`. No se usan llaves de cuentas de servicio.
- Antes del primer `apply`: las VMs de la Fase 2 apagadas o borradas, porque la prueba gratuita permite 8 vCPU encendidas a la vez.

## Pruebas sin credenciales

```bash
infra/terraform/probar.sh
```

Revisa el formato, valida los dos módulos y corre `terraform test` con el proveedor de Google simulado. No crea nada ni gasta créditos. Las pruebas cubren:

- **Topología:** el tope de 8 vCPU, un solo control, IP internas fijas, que solo el control tenga IP pública, OS Login, arranque seguro y el apagado por variable.
- **Firewall:** solo 80 y 443 abiertos a internet; SSH y API solo desde las IP de administración; el health check solo desde Google.
- **Borde y salidas:** el balanceador con los workers, el dominio sslip.io y el inventario de Ansible.
- **Estado:** el bucket privado, versionado y protegido, y las APIs habilitadas.

## Primera vez

```bash
# 1. APIs y bucket del estado
cd infra/terraform/estado
terraform init
terraform apply -var proyecto=<id-del-proyecto>
terraform output -raw backend_produccion > ../produccion/estado.gcs.tfbackend

# 2. Producción
cd ../produccion
cp terraform.tfvars.ejemplo terraform.tfvars        # completar proyecto y cidrs_administracion
terraform init -backend-config=estado.gcs.tfbackend
terraform plan -out produccion.tfplan               # revisar: 4 VMs, 4 reglas, 2 IP, balanceador, NAT
terraform apply produccion.tfplan
terraform output                                     # ip_borde, dominio, ip_control, nodos
terraform output -raw inventario_ansible > ../../ansible/inventario.ini
```

`terraform.tfvars`, `estado.gcs.tfbackend`, los planes y el inventario no se suben a Git: tienen el id del proyecto y las IP del equipo.

## Operación diaria

| Para qué | Comando (en `produccion/`) |
|---|---|
| Apagar todo fuera de las sesiones (discos, IP y reglas se conservan) | `terraform apply -var encendido=false` |
| Encender | `terraform apply -var encendido=true` |
| Ver si alguien cambió algo a mano (drift) | `terraform plan`: muestra la diferencia entre la consola y el código |
| Revertir el drift | `terraform apply`: deja la nube como dice el código |
| Agregar la IP de alguien | Editar `cidrs_administracion` en `terraform.tfvars` y `terraform apply` |

Si el auxiliar cambia una regla de firewall en la consola, `terraform plan` la muestra como `update in-place` sobre `google_compute_firewall.regla["<nombre>"]`. `terraform apply` la deja como estaba. Si apaga una VM, el plan muestra `desired_status` y `apply` la vuelve a encender (comportamiento a confirmar en el ensayo de T15).

## Destruir después de la calificación

```bash
cd infra/terraform/produccion && terraform destroy
gcloud storage rm --recursive --all-versions "gs://<id-del-proyecto>-tfstate/**"   # vaciar el bucket con sus versiones viejas
cd ../estado && terraform destroy -var proyecto=<id-del-proyecto>
# Verificar residuos: nada debe quedar
gcloud compute instances list; gcloud compute disks list; gcloud compute addresses list
gcloud compute forwarding-rules list; gcloud compute firewall-rules list --filter="name~^t23-"
```

El bucket tiene `force_destroy = false`: mientras guarde estado, `terraform destroy` en `estado/` falla a propósito. Si se pierde `estado/terraform.tfstate`, el bucket no se pierde. Se recupera con `terraform import google_storage_bucket.estado <bucket>`.
