# Repositorio de imágenes (T12): Docker en la región del clúster, etiquetas inmutables y limpieza automática.
# Permisos sobre el repositorio y no sobre el proyecto: los nodos solo leen y Jenkins solo publica.
# Diseño: fase3/docs/registro-iam-y-costos.md

variable "registro_versiones_a_conservar" {
  description = "Versiones más recientes de cada imagen que la limpieza nunca borra (margen para volver atrás)"
  type        = number
  default     = 10

  validation {
    condition     = var.registro_versiones_a_conservar >= 3
    error_message = "Conservar al menos 3 versiones por imagen: la actual, la anterior y una más para volver atrás."
  }
}

resource "google_artifact_registry_repository" "imagenes" {
  repository_id = "${var.prefijo}-imagenes"
  location      = var.region
  format        = "DOCKER"
  mode          = "STANDARD_REPOSITORY"
  description   = "Imágenes de la ticketera; la etiqueta es el commit"

  # Una etiqueta de commit nunca apunta a otra imagen: lo desplegado es exactamente lo que se probó
  docker_config {
    immutable_tags = true
  }

  # La limpieza corre sola, más o menos una vez al día. KEEP gana sobre DELETE.
  cleanup_policy_dry_run = false

  cleanup_policies {
    id     = "conservar-recientes"
    action = "KEEP"
    most_recent_versions {
      keep_count = var.registro_versiones_a_conservar
    }
  }

  cleanup_policies {
    id     = "borrar-sin-etiqueta"
    action = "DELETE"
    condition {
      tag_state  = "UNTAGGED"
      older_than = "86400s"
    }
  }

  cleanup_policies {
    id     = "borrar-viejas"
    action = "DELETE"
    condition {
      tag_state  = "ANY"
      older_than = "604800s"
    }
  }

  # El escaneo de vulnerabilidades se cobra por imagen publicada; si se quiere, que lo haga el pipeline
  vulnerability_scanning_config {
    enablement_config = "DISABLED"
  }
}

# El kubelet descarga con el token de la cuenta de los nodos (plugin de credenciales, rol registro de Ansible)
resource "google_artifact_registry_repository_iam_member" "nodos_leen" {
  repository = google_artifact_registry_repository.imagenes.name
  location   = google_artifact_registry_repository.imagenes.location
  role       = "roles/artifactregistry.reader"
  member     = "serviceAccount:${google_service_account.nodos.email}"
}

# writer publica imágenes y etiquetas, pero no puede borrarlas ni cambiar el repositorio ni sus permisos
resource "google_artifact_registry_repository_iam_member" "jenkins_escribe" {
  repository = google_artifact_registry_repository.imagenes.name
  location   = google_artifact_registry_repository.imagenes.location
  role       = "roles/artifactregistry.writer"
  member     = "serviceAccount:${google_service_account.jenkins.email}"
}

output "repositorio_imagenes" {
  description = "Prefijo de las imágenes: <repositorio_imagenes>/<servicio>:<commit>"
  value       = "${var.region}-docker.pkg.dev/${var.proyecto}/${google_artifact_registry_repository.imagenes.repository_id}"
}
