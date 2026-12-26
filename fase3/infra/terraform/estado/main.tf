# Arranque del proyecto (T10): APIs y bucket del estado remoto de Terraform.
# Su propio estado queda en local (terraform.tfstate, fuera de Git): se aplica una vez y casi no cambia.

provider "google" {
  project = var.proyecto
  region  = var.region
  default_labels = {
    proyecto       = "ticketera"
    fase           = "3"
    gestionado-por = "terraform"
  }
}

# APIs que usan T10 (Compute, IAM, Storage), T12 (Artifact Registry, presupuestos con sus canales de Monitoring,
# y STS con IAM Credentials para los tokens cortos de Jenkins) y Terraform mismo
resource "google_project_service" "api" {
  for_each = toset([
    "artifactregistry.googleapis.com",
    "billingbudgets.googleapis.com",
    "cloudresourcemanager.googleapis.com",
    "compute.googleapis.com",
    "iam.googleapis.com",
    "iamcredentials.googleapis.com",
    "monitoring.googleapis.com",
    "storage.googleapis.com",
    "sts.googleapis.com",
  ])

  service = each.value
  # Al destruir este módulo las APIs quedan encendidas: produccion todavía puede depender de ellas
  disable_on_destroy = false
}

resource "google_storage_bucket" "estado" {
  depends_on = [google_project_service.api]

  name     = coalesce(var.nombre_bucket, "${var.proyecto}-tfstate")
  location = upper(var.region)

  storage_class               = "STANDARD"
  uniform_bucket_level_access = true
  public_access_prevention    = "enforced"

  # Con objetos dentro, terraform destroy falla: primero se destruye produccion y se vacía el bucket
  force_destroy = false

  versioning {
    enabled = true
  }

  # Las versiones viejas del estado se borran solas para no acumular costo
  lifecycle_rule {
    condition {
      num_newer_versions = 20
      with_state         = "ARCHIVED"
    }
    action {
      type = "Delete"
    }
  }
}
