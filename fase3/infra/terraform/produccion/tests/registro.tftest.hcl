# Repositorio de imágenes y sus permisos (T12), con el proveedor simulado: sin credenciales ni costo.
mock_provider "google" {}

variables {
  proyecto             = "proyecto-de-prueba"
  cidrs_administracion = ["203.0.113.7/32"]
}

run "repositorio_docker_en_la_region_del_cluster" {
  command = plan

  assert {
    condition = (
      google_artifact_registry_repository.imagenes.repository_id == "t23-imagenes" &&
      google_artifact_registry_repository.imagenes.format == "DOCKER" &&
      google_artifact_registry_repository.imagenes.location == "us-central1"
    )
    error_message = "Un repositorio Docker en us-central1: las descargas desde los nodos no salen de la región"
  }
  assert {
    condition     = google_artifact_registry_repository.imagenes.docker_config[0].immutable_tags
    error_message = "Las etiquetas son inmutables: una etiqueta de commit nunca cambia de imagen"
  }
  assert {
    condition     = google_artifact_registry_repository.imagenes.vulnerability_scanning_config[0].enablement_config == "DISABLED"
    error_message = "El escaneo automático se cobra por imagen: queda apagado"
  }
}

run "limpieza_automatica_que_conserva_las_recientes" {
  command = plan

  assert {
    condition     = !google_artifact_registry_repository.imagenes.cleanup_policy_dry_run
    error_message = "La limpieza borra de verdad, no solo simula"
  }
  assert {
    condition = anytrue([
      for p in google_artifact_registry_repository.imagenes.cleanup_policies :
      p.action == "KEEP" && try(p.most_recent_versions[0].keep_count, 0) == 10
    ])
    error_message = "Siempre se conservan las 10 versiones más recientes de cada imagen (para volver atrás)"
  }
  assert {
    condition = anytrue([
      for p in google_artifact_registry_repository.imagenes.cleanup_policies :
      p.action == "DELETE" && try(p.condition[0].tag_state, "") == "UNTAGGED"
    ])
    error_message = "Las capas sin etiqueta se borran"
  }
}

run "nodos_solo_leen_y_jenkins_solo_escribe_aqui" {
  command = apply

  assert {
    condition = (
      google_artifact_registry_repository_iam_member.nodos_leen.role == "roles/artifactregistry.reader" &&
      google_artifact_registry_repository_iam_member.nodos_leen.member == "serviceAccount:${google_service_account.nodos.email}"
    )
    error_message = "La cuenta de los nodos solo puede leer: cualquier pod puede pedir su token"
  }
  assert {
    condition = (
      google_artifact_registry_repository_iam_member.jenkins_escribe.role == "roles/artifactregistry.writer" &&
      google_artifact_registry_repository_iam_member.jenkins_escribe.member == "serviceAccount:${google_service_account.jenkins.email}"
    )
    error_message = "Jenkins puede publicar imágenes, pero no borrarlas ni administrar el repositorio"
  }
  assert {
    condition = alltrue([
      for p in [google_artifact_registry_repository_iam_member.nodos_leen, google_artifact_registry_repository_iam_member.jenkins_escribe] :
      p.repository == google_artifact_registry_repository.imagenes.name && p.location == "us-central1"
    ])
    error_message = "Los permisos son sobre este repositorio, no sobre todo el proyecto"
  }
}

run "salida_con_la_ruta_de_las_imagenes" {
  command = apply

  assert {
    condition     = output.repositorio_imagenes == "us-central1-docker.pkg.dev/proyecto-de-prueba/t23-imagenes"
    error_message = "Las imágenes se llaman <region>-docker.pkg.dev/<proyecto>/<repositorio>/<servicio>:<commit>"
  }
}

run "rechaza_conservar_menos_de_3_versiones" {
  command = plan

  variables {
    registro_versiones_a_conservar = 2
  }

  expect_failures = [var.registro_versiones_a_conservar]
}
