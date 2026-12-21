# Pruebas sin credenciales ni costo: el proveedor de Google es simulado.
# Uso: terraform init -backend=false && terraform test
mock_provider "google" {}

variables {
  proyecto = "proyecto-de-prueba"
}

run "bucket_privado_versionado_y_protegido" {
  command = plan

  assert {
    condition     = google_storage_bucket.estado.name == "proyecto-de-prueba-tfstate"
    error_message = "Por defecto el bucket se llama <proyecto>-tfstate"
  }
  assert {
    condition     = google_storage_bucket.estado.location == "US-CENTRAL1"
    error_message = "El bucket va en us-central1, dentro de la capa gratuita de Cloud Storage"
  }
  assert {
    condition     = google_storage_bucket.estado.versioning[0].enabled
    error_message = "Sin versionado no se puede volver a un estado anterior"
  }
  assert {
    condition     = google_storage_bucket.estado.public_access_prevention == "enforced"
    error_message = "El estado nunca puede ser público"
  }
  assert {
    condition     = google_storage_bucket.estado.uniform_bucket_level_access
    error_message = "Permisos solo por IAM, sin ACL por objeto"
  }
  assert {
    condition     = !google_storage_bucket.estado.force_destroy
    error_message = "terraform destroy no debe borrar un bucket que todavía guarda estado"
  }
}

run "nombre_explicito" {
  command = plan

  variables {
    nombre_bucket = "bucket-de-prueba-explicito"
  }

  assert {
    condition     = google_storage_bucket.estado.name == "bucket-de-prueba-explicito"
    error_message = "nombre_bucket debe reemplazar el nombre por defecto"
  }
}

run "configuracion_del_backend" {
  command = apply

  assert {
    condition     = output.backend_produccion == "bucket = \"proyecto-de-prueba-tfstate\"\nprefix = \"produccion\"\n"
    error_message = "La salida debe poder guardarse tal cual como archivo -backend-config"
  }
}

run "apis_habilitadas_sin_apagarlas_al_destruir" {
  command = plan

  assert {
    condition = toset([for s in google_project_service.api : s.service]) == toset([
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
    error_message = "Las APIs que usan T10 a T12 se habilitan aquí, no a mano"
  }
  assert {
    condition     = alltrue([for s in google_project_service.api : !s.disable_on_destroy])
    error_message = "Destruir este módulo no debe apagar APIs que otros recursos todavía usan"
  }
}
