# Identidad de Jenkins con tokens de corta duración (T12), con el proveedor simulado: sin credenciales ni costo.
mock_provider "google" {
  override_resource {
    target = google_iam_workload_identity_pool.cluster
    values = { name = "projects/123456789012/locations/global/workloadIdentityPools/t23-cluster" }
  }
  override_resource {
    target = google_iam_workload_identity_pool_provider.cluster
    values = { name = "projects/123456789012/locations/global/workloadIdentityPools/t23-cluster/providers/kubernetes" }
  }
  override_resource {
    target = google_service_account.jenkins
    values = { email = "t23-jenkins@proyecto-de-prueba.iam.gserviceaccount.com" }
  }
}

variables {
  proyecto             = "proyecto-de-prueba"
  cidrs_administracion = ["203.0.113.7/32"]
  # Forma de lo que devuelve kubectl get --raw /openid/v1/jwks (la clave es de mentira)
  jwks_prueba = "{\"keys\":[{\"use\":\"sig\",\"kty\":\"RSA\",\"kid\":\"prueba\",\"alg\":\"RS256\",\"n\":\"AQAB\",\"e\":\"AQAB\"}]}"
}

run "cuenta_propia_para_jenkins" {
  command = plan

  assert {
    condition     = google_service_account.jenkins.account_id == "t23-jenkins"
    error_message = "Jenkins tiene su propia cuenta de servicio, separada de la de los nodos"
  }
}

run "sin_jwks_todavia_no_hay_proveedor" {
  command = apply

  assert {
    condition     = length(google_iam_workload_identity_pool_provider.cluster) == 0
    error_message = "Antes de kubeadm init no hay claves del clúster: el proveedor se crea en un segundo apply"
  }
  assert {
    condition     = output.audiencia_jenkins == null
    error_message = "Sin proveedor no hay audiencia que publicar"
  }
}

run "con_jwks_confia_solo_en_el_agente_de_jenkins" {
  command = apply

  variables {
    jwks_cluster = var.jwks_prueba
  }

  assert {
    condition = (
      google_iam_workload_identity_pool_provider.cluster[0].oidc[0].issuer_uri == "https://kubernetes.default.svc.cluster.local" &&
      google_iam_workload_identity_pool_provider.cluster[0].oidc[0].jwks_json == var.jwks_prueba
    )
    error_message = "El proveedor valida los tokens con el emisor de kubeadm y las claves subidas (el API no es público)"
  }
  assert {
    condition     = google_iam_workload_identity_pool_provider.cluster[0].attribute_mapping["google.subject"] == "assertion.sub"
    error_message = "El sujeto federado es la cuenta de servicio de Kubernetes"
  }
  assert {
    condition     = google_iam_workload_identity_pool_provider.cluster[0].attribute_condition == "assertion.sub == 'system:serviceaccount:ci:agente'"
    error_message = "Solo el agente de Jenkins (namespace ci, cuenta agente) puede cambiar su token"
  }
}

run "el_agente_actua_como_la_cuenta_de_jenkins" {
  command = apply

  variables {
    jwks_cluster = var.jwks_prueba
  }

  assert {
    condition = (
      google_service_account_iam_member.jenkins_federado.service_account_id == "projects/proyecto-de-prueba/serviceAccounts/t23-jenkins@proyecto-de-prueba.iam.gserviceaccount.com" &&
      google_service_account_iam_member.jenkins_federado.role == "roles/iam.workloadIdentityUser"
    )
    error_message = "El agente obtiene tokens de la cuenta de Jenkins y de ninguna otra"
  }
  assert {
    condition     = google_service_account_iam_member.jenkins_federado.member == "principal://iam.googleapis.com/projects/123456789012/locations/global/workloadIdentityPools/t23-cluster/subject/system:serviceaccount:ci:agente"
    error_message = "El permiso es para un único sujeto del pool, no para todo el pool"
  }
}

run "salidas_para_el_pipeline" {
  command = apply

  variables {
    jwks_cluster = var.jwks_prueba
  }

  assert {
    condition     = output.audiencia_jenkins == "//iam.googleapis.com/projects/123456789012/locations/global/workloadIdentityPools/t23-cluster/providers/kubernetes"
    error_message = "La audiencia del token proyectado y del intercambio en STS es el nombre completo del proveedor"
  }
  assert {
    condition     = output.cuenta_jenkins == "t23-jenkins@proyecto-de-prueba.iam.gserviceaccount.com"
    error_message = "El pipeline necesita el correo de la cuenta de Jenkins para pedir su token"
  }
}

run "otro_namespace_y_cuenta_de_kubernetes" {
  command = apply

  variables {
    jwks_cluster       = var.jwks_prueba
    jenkins_namespace  = "jenkins"
    jenkins_cuenta_k8s = "constructor"
  }

  assert {
    condition     = endswith(google_service_account_iam_member.jenkins_federado.member, "/subject/system:serviceaccount:jenkins:constructor")
    error_message = "El sujeto sigue a las variables si Operación usa otros nombres"
  }
}

run "rechaza_jwks_que_no_es_un_juego_de_claves" {
  command = plan

  variables {
    jwks_cluster = "no-es-json"
  }

  expect_failures = [var.jwks_cluster]
}

run "rechaza_emisor_sin_https" {
  command = plan

  variables {
    emisor_cluster = "http://kubernetes.default.svc.cluster.local"
  }

  expect_failures = [var.emisor_cluster]
}
