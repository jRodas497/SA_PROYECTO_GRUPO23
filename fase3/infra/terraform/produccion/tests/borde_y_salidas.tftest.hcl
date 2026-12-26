mock_provider "google" {
  override_resource {
    target = google_compute_address.borde
    values = { address = "34.10.20.30" }
  }
  override_resource {
    target = google_compute_address.control
    values = { address = "34.10.20.40" }
  }
}

variables {
  proyecto             = "proyecto-de-prueba"
  cidrs_administracion = ["203.0.113.7/32"]
}

run "balanceador_con_los_workers" {
  command = apply

  assert {
    condition     = length(google_compute_target_pool.borde.instances) == 3
    error_message = "El balanceador reparte entre los tres workers, no incluye al control"
  }
  assert {
    condition     = google_compute_forwarding_rule.web.ip_address == "34.10.20.30" && google_compute_forwarding_rule.web.port_range == "80-443"
    error_message = "La regla de reenvío usa la IP estática del borde"
  }
  assert {
    condition     = google_compute_http_health_check.borde.port == 8080 && google_compute_http_health_check.borde.request_path == "/ping"
    error_message = "El health check consulta /ping de Traefik"
  }
}

run "salidas_para_el_equipo" {
  command = apply

  assert {
    condition     = output.dominio == "34-10-20-30.sslip.io"
    error_message = "El dominio es la IP del borde con guiones en sslip.io"
  }
  assert {
    condition     = output.ip_control == "34.10.20.40"
    error_message = "ip_control es la IP estática del control"
  }
  assert {
    condition     = output.nodos["t23-w2"].ip_interna == "10.10.0.12" && output.nodos["t23-cp"].rol == "control"
    error_message = "nodos da IP interna y rol de cada nodo"
  }
}

run "inventario_de_ansible" {
  command = apply

  assert {
    condition     = strcontains(output.inventario_ansible, "t23-cp ansible_host=34.10.20.40 ip_interna=10.10.0.10")
    error_message = "Ansible entra al control por su IP pública"
  }
  assert {
    condition     = strcontains(output.inventario_ansible, "t23-w1 ansible_host=10.10.0.11 ip_interna=10.10.0.11")
    error_message = "A los workers se entra por su IP interna, saltando por el control"
  }
  assert {
    condition     = strcontains(output.inventario_ansible, "ip_publica_control=34.10.20.40") && strcontains(output.inventario_ansible, "dominio=34-10-20-30.sslip.io")
    error_message = "El inventario lleva los datos que necesita kubeadm (certSANs) y el borde"
  }
}
