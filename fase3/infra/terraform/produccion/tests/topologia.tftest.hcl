# Pruebas sin credenciales ni costo: el proveedor de Google es simulado.
# Uso: terraform init -backend=false && terraform test
mock_provider "google" {}

variables {
  proyecto             = "proyecto-de-prueba"
  cidrs_administracion = ["203.0.113.7/32"]
}

run "propuesta_cabe_en_la_prueba_gratuita" {
  command = plan

  assert {
    condition     = length(google_compute_instance.nodo) == 4
    error_message = "La propuesta es un control y tres workers"
  }
  assert {
    condition     = google_compute_instance.nodo["cp"].machine_type == "e2-standard-2"
    error_message = "El control es e2-standard-2"
  }
  assert {
    condition     = alltrue([for k in ["w1", "w2", "w3"] : google_compute_instance.nodo[k].machine_type == "e2-highmem-2"])
    error_message = "Los workers son e2-highmem-2"
  }
  assert {
    condition     = google_compute_instance.nodo["cp"].name == "t23-cp"
    error_message = "Los nodos se llaman <prefijo>-<clave> y no chocan con las VMs de la Fase 2"
  }
}

run "rechaza_mas_de_8_vcpu" {
  command = plan

  variables {
    nodos = {
      cp = { rol = "control", tipo = "e2-standard-4", ip_host = 10 }
      w1 = { rol = "worker", tipo = "e2-standard-2", ip_host = 11 }
      w2 = { rol = "worker", tipo = "e2-standard-2", ip_host = 12 }
      w3 = { rol = "worker", tipo = "e2-standard-2", ip_host = 13 }
    }
  }

  expect_failures = [var.nodos]
}

run "rechaza_tipo_desconocido" {
  command = plan

  variables {
    nodos = {
      cp = { rol = "control", tipo = "n2-standard-2", ip_host = 10 }
      w1 = { rol = "worker", tipo = "e2-standard-2", ip_host = 11 }
      w2 = { rol = "worker", tipo = "e2-standard-2", ip_host = 12 }
    }
  }

  expect_failures = [var.nodos]
}

run "exige_un_control_y_dos_workers" {
  command = plan

  variables {
    nodos = {
      cp1 = { rol = "control", tipo = "e2-standard-2", ip_host = 10 }
      cp2 = { rol = "control", tipo = "e2-standard-2", ip_host = 11 }
      w1  = { rol = "worker", tipo = "e2-standard-2", ip_host = 12 }
    }
  }

  expect_failures = [var.nodos]
}

run "acepta_la_topologia_de_la_fase_2" {
  command = plan

  variables {
    nodos = {
      cp = { rol = "control", tipo = "e2-standard-4", ip_host = 10 }
      w1 = { rol = "worker", tipo = "e2-standard-2", ip_host = 11 }
      w2 = { rol = "worker", tipo = "e2-standard-2", ip_host = 12 }
    }
  }

  assert {
    condition     = length(google_compute_instance.nodo) == 3
    error_message = "La alternativa A de plataforma-gcp.md debe seguir siendo válida"
  }
}

run "ip_internas_fijas_y_solo_el_control_con_ip_publica" {
  command = plan

  assert {
    condition     = google_compute_instance.nodo["cp"].network_interface[0].network_ip == "10.10.0.10"
    error_message = "El control usa 10.10.0.10"
  }
  assert {
    condition     = google_compute_instance.nodo["w3"].network_interface[0].network_ip == "10.10.0.13"
    error_message = "Cada worker tiene su IP interna fija"
  }
  assert {
    condition     = length(google_compute_instance.nodo["cp"].network_interface[0].access_config) == 1
    error_message = "El control tiene IP pública para SSH y el API"
  }
  assert {
    condition     = alltrue([for k in ["w1", "w2", "w3"] : length(google_compute_instance.nodo[k].network_interface[0].access_config) == 0])
    error_message = "Los workers no tienen IP pública: salen por Cloud NAT"
  }
}

run "os_login_arranque_seguro_y_cuenta_propia" {
  command = plan

  assert {
    condition     = alltrue([for n in google_compute_instance.nodo : n.metadata["enable-oslogin"] == "TRUE" && n.metadata["block-project-ssh-keys"] == "TRUE"])
    error_message = "SSH solo con OS Login (IAM), sin llaves en metadatos"
  }
  assert {
    condition     = alltrue([for n in google_compute_instance.nodo : n.shielded_instance_config[0].enable_secure_boot])
    error_message = "Arranque seguro en todos los nodos"
  }
  assert {
    condition     = google_service_account.nodos.account_id == "t23-nodos"
    error_message = "Los nodos usan una cuenta de servicio propia, no la predeterminada de Compute Engine"
  }
}

run "apagado_por_variable" {
  command = plan

  variables {
    encendido = false
  }

  assert {
    condition     = alltrue([for n in google_compute_instance.nodo : n.desired_status == "TERMINATED"])
    error_message = "encendido = false apaga todas las VMs sin borrar discos ni IP"
  }
}
