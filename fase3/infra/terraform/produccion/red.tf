resource "google_compute_network" "red" {
  name                    = "${var.prefijo}-red"
  auto_create_subnetworks = false
  routing_mode            = "REGIONAL"
}

resource "google_compute_subnetwork" "nodos" {
  name          = "${var.prefijo}-nodos"
  region        = var.region
  network       = google_compute_network.red.id
  ip_cidr_range = var.cidr_nodos

  # Artifact Registry y Cloud Storage sin pasar por internet
  private_ip_google_access = true
}

# Salida a internet de los workers, que no tienen IP pública (paquetes, imágenes públicas, ACME)
resource "google_compute_router" "salida" {
  name    = "${var.prefijo}-router"
  region  = var.region
  network = google_compute_network.red.id
}

resource "google_compute_router_nat" "salida" {
  name                               = "${var.prefijo}-nat"
  region                             = var.region
  router                             = google_compute_router.salida.name
  nat_ip_allocate_option             = "AUTO_ONLY"
  source_subnetwork_ip_ranges_to_nat = "LIST_OF_SUBNETWORKS"

  subnetwork {
    name                    = google_compute_subnetwork.nodos.id
    source_ip_ranges_to_nat = ["ALL_IP_RANGES"]
  }

  log_config {
    enable = true
    filter = "ERRORS_ONLY"
  }
}
