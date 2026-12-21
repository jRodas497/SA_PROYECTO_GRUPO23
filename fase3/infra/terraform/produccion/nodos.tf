# Cuenta de servicio propia de las VMs, sin roles por ahora. T12 le da solo lectura de Artifact Registry.
# Cualquier pod puede pedir su token al servidor de metadatos: nunca darle permisos de escritura.
resource "google_service_account" "nodos" {
  account_id   = "${var.prefijo}-nodos"
  display_name = "Nodos del clúster de la ticketera"
}

# IP pública fija del control: el certificado del API la incluye y el kubeconfig sobrevive a apagar y encender
resource "google_compute_address" "control" {
  name         = "${var.prefijo}-ip-control"
  region       = var.region
  address_type = "EXTERNAL"
  network_tier = "PREMIUM"
}

resource "google_compute_instance" "nodo" {
  for_each = var.nodos

  name         = local.nombres[each.key]
  machine_type = each.value.tipo
  zone         = var.zona
  labels       = { rol = each.value.rol }
  tags         = each.value.rol == "control" ? [local.tag_nodo, local.tag_control] : [local.tag_nodo, local.tag_borde]

  # Apagar y encender desde Terraform, sin drift: terraform apply -var encendido=false
  desired_status            = var.encendido ? "RUNNING" : "TERMINATED"
  allow_stopping_for_update = true
  deletion_protection       = false

  boot_disk {
    auto_delete = true
    initialize_params {
      image = var.imagen
      size  = each.value.disco_gb
      type  = var.tipo_disco
    }
  }

  network_interface {
    subnetwork = google_compute_subnetwork.nodos.id
    # IP interna fija: kubeadm, Calico y el inventario no cambian al apagar y encender
    network_ip = cidrhost(var.cidr_nodos, each.value.ip_host)

    # Solo el control tiene IP pública (SSH y API desde las IP del equipo)
    dynamic "access_config" {
      for_each = each.value.rol == "control" ? [google_compute_address.control.address] : []
      content {
        nat_ip       = access_config.value
        network_tier = "PREMIUM"
      }
    }
  }

  metadata = {
    enable-oslogin         = "TRUE"
    block-project-ssh-keys = "TRUE"
  }

  service_account {
    email  = google_service_account.nodos.email
    scopes = ["cloud-platform"]
  }

  shielded_instance_config {
    enable_secure_boot          = true
    enable_vtpm                 = true
    enable_integrity_monitoring = true
  }

  scheduling {
    provisioning_model  = "STANDARD"
    automatic_restart   = true
    on_host_maintenance = "MIGRATE"
  }

  lifecycle {
    # Una imagen nueva de Ubuntu no debe recrear un nodo ya instalado
    ignore_changes = [boot_disk[0].initialize_params[0].image]
  }
}
