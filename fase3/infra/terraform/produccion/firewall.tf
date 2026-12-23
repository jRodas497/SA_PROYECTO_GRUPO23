# Todo lo que entra a la VPC. La red es de modo personalizado: lo que no está aquí se niega.
# Un cambio hecho a mano a una de estas reglas aparece en terraform plan y terraform apply lo revierte. Una regla
# nueva creada a mano no está en el estado y no aparece en el plan: se busca con gcloud compute firewall-rules list.

locals {
  # Rangos de los health checks de Google para balanceadores con target pool
  rangos_health_check = ["35.191.0.0/16", "209.85.152.0/22", "209.85.204.0/22"]

  reglas_firewall = {
    interno = {
      descripcion = "Tráfico del clúster entre nodos y pods: API, kubelet, VXLAN de Calico y NodePorts"
      origen      = [var.cidr_nodos, var.cidr_pods]
      destino     = local.tag_nodo
      permitir    = { tcp = [], udp = [], icmp = [] }
    }
    admin = {
      descripcion = "SSH y API de Kubernetes solo desde las IP del equipo y del auxiliar"
      origen      = var.cidrs_administracion
      destino     = local.tag_control
      permitir    = { tcp = ["22", "6443"] }
    }
    web = {
      descripcion = "HTTPS público del celular; HTTP solo para el reto ACME y redirigir a HTTPS"
      origen      = ["0.0.0.0/0"]
      destino     = local.tag_borde
      permitir    = { tcp = ["80", "443"] }
    }
    salud = {
      descripcion = "Health check del balanceador hacia Traefik"
      origen      = local.rangos_health_check
      destino     = local.tag_borde
      permitir    = { tcp = [tostring(var.borde_puerto_salud)] }
    }
  }
}

resource "google_compute_firewall" "regla" {
  for_each = local.reglas_firewall

  name          = "${var.prefijo}-${each.key}"
  description   = each.value.descripcion
  network       = google_compute_network.red.id
  direction     = "INGRESS"
  priority      = 1000
  source_ranges = each.value.origen
  target_tags   = [each.value.destino]

  dynamic "allow" {
    for_each = each.value.permitir
    content {
      protocol = allow.key
      ports    = allow.value
    }
  }
}
