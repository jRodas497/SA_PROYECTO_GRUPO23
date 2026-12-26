# IP pública del sitio y balanceador de red de paso (passthrough) con target pool.
# Traefik recibe el 80 y el 443 de cada worker (hostPort, T14); si un worker se apaga,
# el health check lo saca y el tráfico sigue por los otros.

resource "google_compute_address" "borde" {
  name         = "${var.prefijo}-ip-borde"
  region       = var.region
  address_type = "EXTERNAL"
  network_tier = "PREMIUM"
}

resource "google_compute_http_health_check" "borde" {
  name                = "${var.prefijo}-salud-borde"
  port                = var.borde_puerto_salud
  request_path        = var.borde_ruta_salud
  check_interval_sec  = 5
  timeout_sec         = 3
  healthy_threshold   = 2
  unhealthy_threshold = 2
}

resource "google_compute_target_pool" "borde" {
  name             = "${var.prefijo}-borde"
  region           = var.region
  instances        = [for k in local.workers : google_compute_instance.nodo[k].self_link]
  health_checks    = [google_compute_http_health_check.borde.name]
  session_affinity = "NONE"
}

resource "google_compute_forwarding_rule" "web" {
  name                  = "${var.prefijo}-web"
  region                = var.region
  ip_address            = google_compute_address.borde.address
  ip_protocol           = "TCP"
  port_range            = "80-443"
  load_balancing_scheme = "EXTERNAL"
  network_tier          = "PREMIUM"
  target                = google_compute_target_pool.borde.self_link
}
