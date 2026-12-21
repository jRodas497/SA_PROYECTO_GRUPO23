mock_provider "google" {}

variables {
  proyecto             = "proyecto-de-prueba"
  cidrs_administracion = ["203.0.113.7/32", "198.51.100.20/32"]
}

run "red_propia_sin_reglas_por_defecto" {
  command = plan

  assert {
    condition     = !google_compute_network.red.auto_create_subnetworks
    error_message = "La VPC es de modo personalizado"
  }
  assert {
    condition     = google_compute_subnetwork.nodos.ip_cidr_range == "10.10.0.0/24" && google_compute_subnetwork.nodos.private_ip_google_access
    error_message = "Subred 10.10.0.0/24 con Private Google Access"
  }
}

run "solo_80_y_443_abiertos_a_internet" {
  command = plan

  assert {
    condition     = alltrue([for k, r in google_compute_firewall.regla : k == "web" || !contains(r.source_ranges, "0.0.0.0/0")])
    error_message = "Ninguna regla salvo web acepta tráfico de cualquier origen"
  }
  assert {
    condition     = toset(flatten([for a in google_compute_firewall.regla["web"].allow : a.ports])) == toset(["80", "443"])
    error_message = "La regla web solo abre 80 y 443"
  }
  assert {
    condition     = google_compute_firewall.regla["web"].target_tags == toset(["t23-borde"])
    error_message = "La regla web solo aplica a los nodos del borde"
  }
  assert {
    condition     = keys(google_compute_firewall.regla) == ["admin", "interno", "salud", "web"]
    error_message = "Una regla nueva debe agregarse a esta prueba a propósito"
  }
}

run "api_y_ssh_solo_desde_administracion" {
  command = plan

  assert {
    condition     = google_compute_firewall.regla["admin"].source_ranges == toset(["203.0.113.7/32", "198.51.100.20/32"])
    error_message = "SSH y API solo desde las IP del equipo"
  }
  assert {
    condition     = toset(flatten([for a in google_compute_firewall.regla["admin"].allow : a.ports])) == toset(["22", "6443"])
    error_message = "La regla admin solo abre 22 y 6443"
  }
  assert {
    condition     = google_compute_firewall.regla["admin"].target_tags == toset(["t23-control"])
    error_message = "SSH y API solo llegan al control; a los workers se entra desde la VPC"
  }
}

run "health_check_solo_desde_google" {
  command = plan

  assert {
    condition     = google_compute_firewall.regla["salud"].source_ranges == toset(["35.191.0.0/16", "209.85.152.0/22", "209.85.204.0/22"])
    error_message = "El puerto de salud solo acepta los rangos de health check de Google"
  }
  assert {
    condition     = toset(flatten([for a in google_compute_firewall.regla["salud"].allow : a.ports])) == toset(["8080"])
    error_message = "El health check va al puerto de Traefik"
  }
}

run "rechaza_administracion_abierta" {
  command = plan

  variables {
    cidrs_administracion = ["0.0.0.0/0"]
  }

  expect_failures = [var.cidrs_administracion]
}

run "rechaza_rangos_amplios" {
  command = plan

  variables {
    cidrs_administracion = ["200.0.0.0/8"]
  }

  expect_failures = [var.cidrs_administracion]
}
