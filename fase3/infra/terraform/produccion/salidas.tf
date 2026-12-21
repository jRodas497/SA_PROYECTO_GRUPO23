# Contrato con el resto del equipo (plataforma-gcp.md, sección 8). Ninguna salida es secreta.

output "ip_borde" {
  description = "IP pública del sitio (balanceador)"
  value       = google_compute_address.borde.address
}

output "dominio" {
  description = "Dominio base en sslip.io; los hosts públicos cuelgan de él (ticketera.<dominio>, auth.<dominio>)"
  value       = "${replace(google_compute_address.borde.address, ".", "-")}.sslip.io"
}

output "ip_control" {
  description = "IP pública del nodo de control: SSH y API de Kubernetes desde las IP del equipo"
  value       = google_compute_address.control.address
}

output "nodos" {
  description = "Nombre de cada nodo con su rol, tipo e IP interna"
  value = {
    for k, n in var.nodos : local.nombres[k] => {
      rol        = n.rol
      tipo       = n.tipo
      ip_interna = cidrhost(var.cidr_nodos, n.ip_host)
    }
  }
}

output "inventario_ansible" {
  description = "Inventario de T11: terraform output -raw inventario_ansible > ../../ansible/inventario.ini"
  value = templatefile("${path.module}/plantillas/inventario.ini.tftpl", {
    control = [
      for k, n in var.nodos : {
        nombre     = local.nombres[k]
        ip_interna = cidrhost(var.cidr_nodos, n.ip_host)
      } if n.rol == "control"
    ]
    workers = [
      for k, n in var.nodos : {
        nombre     = local.nombres[k]
        ip_interna = cidrhost(var.cidr_nodos, n.ip_host)
      } if n.rol == "worker"
    ]
    ip_control = google_compute_address.control.address
    ip_borde   = google_compute_address.borde.address
    dominio    = "${replace(google_compute_address.borde.address, ".", "-")}.sslip.io"
  })
}
