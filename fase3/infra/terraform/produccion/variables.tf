variable "proyecto" {
  description = "Id del proyecto de GCP"
  type        = string
}

variable "region" {
  description = "Región de la red, las IP y el balanceador"
  type        = string
  default     = "us-central1"
}

variable "zona" {
  description = "Zona de las VMs (todas en la misma)"
  type        = string
  default     = "us-central1-a"
}

variable "prefijo" {
  description = "Prefijo de todos los nombres. Distinto de los nombres de las VMs de la Fase 2"
  type        = string
  default     = "t23"

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,10}$", var.prefijo))
    error_message = "Minúsculas, números y guiones, de 2 a 11 caracteres."
  }
}

variable "cidr_nodos" {
  description = "Subred de las VMs"
  type        = string
  default     = "10.10.0.0/24"
}

variable "cidr_pods" {
  description = "Red de pods de Calico (POD_CIDR de la Fase 2)"
  type        = string
  default     = "10.32.0.0/16"
}

variable "cidrs_administracion" {
  description = "IP públicas del equipo y del auxiliar que pueden entrar por SSH y al API de Kubernetes"
  type        = list(string)

  validation {
    condition     = length(var.cidrs_administracion) > 0
    error_message = "Hace falta al menos una IP de administración."
  }

  validation {
    condition = alltrue([
      for c in var.cidrs_administracion : can(cidrhost(c, 0)) && tonumber(split("/", c)[1]) >= 24
    ])
    error_message = "Cada entrada es un CIDR IPv4 de /24 o más específico (lo normal es /32); 0.0.0.0/0 no se acepta."
  }
}

variable "nodos" {
  description = "Nodos del clúster: clave = sufijo del nombre, rol control o worker, tipo de máquina y host dentro de cidr_nodos"
  type = map(object({
    rol      = string
    tipo     = string
    ip_host  = number
    disco_gb = optional(number, 50)
  }))
  default = {
    cp = { rol = "control", tipo = "e2-standard-2", ip_host = 10 }
    w1 = { rol = "worker", tipo = "e2-highmem-2", ip_host = 11 }
    w2 = { rol = "worker", tipo = "e2-highmem-2", ip_host = 12 }
    w3 = { rol = "worker", tipo = "e2-highmem-2", ip_host = 13 }
  }

  validation {
    condition     = alltrue([for n in values(var.nodos) : contains(["control", "worker"], n.rol)])
    error_message = "El rol de cada nodo es control o worker."
  }

  validation {
    condition = (
      length([for n in values(var.nodos) : n if n.rol == "control"]) == 1 &&
      length([for n in values(var.nodos) : n if n.rol == "worker"]) >= 2
    )
    error_message = "Un solo nodo de control (kubeadm sin plano de control HA) y al menos dos workers."
  }

  validation {
    condition     = alltrue([for n in values(var.nodos) : contains(keys(local.vcpus_por_tipo), n.tipo)])
    error_message = "Tipo de máquina sin su cantidad de vCPU en local.vcpus_por_tipo (main.tf)."
  }

  validation {
    condition     = sum(concat([0], [for n in values(var.nodos) : lookup(local.vcpus_por_tipo, n.tipo, 0)])) <= 8
    error_message = "La prueba gratuita permite 8 vCPU encendidas a la vez."
  }

  validation {
    condition     = length(distinct([for n in values(var.nodos) : n.ip_host])) == length(var.nodos)
    error_message = "Cada nodo necesita un ip_host distinto."
  }
}

variable "imagen" {
  description = "Imagen de arranque (familia de Ubuntu 24.04, como en la Fase 2)"
  type        = string
  default     = "ubuntu-os-cloud/ubuntu-2404-lts-amd64"
}

variable "tipo_disco" {
  description = "Tipo de disco de arranque; los volúmenes local-path viven en él"
  type        = string
  default     = "pd-balanced"
}

variable "encendido" {
  description = "false apaga todas las VMs (conserva discos, IP y reglas); true las enciende"
  type        = bool
  default     = true
}

variable "borde_puerto_salud" {
  description = "Puerto del health check del balanceador (entrypoint traefik)"
  type        = number
  default     = 8080
}

variable "borde_ruta_salud" {
  description = "Ruta del health check del balanceador"
  type        = string
  default     = "/ping"
}
