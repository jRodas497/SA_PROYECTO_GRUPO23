# Infraestructura de producción en Compute Engine (T10): red, firewall, IP estáticas, balanceador del borde y VMs.
# Diseño y decisiones: fase3/docs/plataforma-gcp.md. Uso: README.md de esta carpeta.

provider "google" {
  project        = var.proyecto
  region         = var.region
  zone           = var.zona
  default_labels = local.etiquetas
}

locals {
  etiquetas = {
    proyecto       = "ticketera"
    fase           = "3"
    gestionado-por = "terraform"
  }

  # vCPU por tipo de máquina, para validar el tope de 8 vCPU de la prueba gratuita
  vcpus_por_tipo = {
    "e2-medium"     = 2
    "e2-standard-2" = 2
    "e2-highmem-2"  = 2
    "e2-standard-4" = 4
    "e2-highmem-4"  = 4
  }

  # Etiquetas de red: las reglas de firewall eligen a qué VMs aplican
  tag_nodo    = "${var.prefijo}-nodo"
  tag_control = "${var.prefijo}-control"
  tag_borde   = "${var.prefijo}-borde"

  nombres = { for k, n in var.nodos : k => "${var.prefijo}-${k}" }
  workers = [for k, n in var.nodos : k if n.rol == "worker"]
}
