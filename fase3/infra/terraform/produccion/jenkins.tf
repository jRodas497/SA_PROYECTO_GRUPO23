# Identidad de Jenkins en GCP (T12): tokens de corta duración sin llaves de cuenta de servicio.
# El agente de Jenkins presenta un token de su cuenta de Kubernetes; STS lo valida con las claves públicas del
# clúster y IAM Credentials entrega un token de t23-jenkins que dura minutos. Ninguna llave vive en Git ni en el estado.
# Diseño y pasos: fase3/docs/registro-iam-y-costos.md. Script del agente: fase3/infra/registro/token-registro.sh

variable "jenkins_namespace" {
  description = "Namespace del pod agente de Jenkins que construye y publica imágenes"
  type        = string
  default     = "ci"
}

variable "jenkins_cuenta_k8s" {
  description = "Cuenta de servicio de Kubernetes del pod agente de Jenkins"
  type        = string
  default     = "agente"
}

variable "emisor_cluster" {
  description = "Emisor (iss) de los tokens del clúster: kubectl get --raw /.well-known/openid-configuration"
  type        = string
  default     = "https://kubernetes.default.svc.cluster.local"

  validation {
    condition     = startswith(var.emisor_cluster, "https://")
    error_message = "El emisor de un proveedor OIDC de Workload Identity Federation empieza con https://."
  }
}

variable "jwks_cluster" {
  description = "Claves públicas que firman los tokens del clúster (kubectl get --raw /openid/v1/jwks). null hasta que exista el clúster"
  type        = string
  default     = null

  validation {
    condition     = var.jwks_cluster == null || try(length(jsondecode(var.jwks_cluster).keys) > 0, false)
    error_message = "jwks_cluster es el JSON de /openid/v1/jwks, con al menos una clave en keys."
  }
}

locals {
  sujeto_jenkins = "system:serviceaccount:${var.jenkins_namespace}:${var.jenkins_cuenta_k8s}"
}

resource "google_service_account" "jenkins" {
  account_id   = "${var.prefijo}-jenkins"
  display_name = "Jenkins: publica imágenes en Artifact Registry"
}

# Al borrarse, el pool queda 30 días en la papelera y su id no se puede reusar en ese tiempo
resource "google_iam_workload_identity_pool" "cluster" {
  workload_identity_pool_id = "${var.prefijo}-cluster"
  display_name              = "Clúster kubeadm de la ticketera"
}

# Segundo apply, después de kubeadm init: el API del clúster no es público, así que se suben sus claves
resource "google_iam_workload_identity_pool_provider" "cluster" {
  count = var.jwks_cluster == null ? 0 : 1

  workload_identity_pool_id          = google_iam_workload_identity_pool.cluster.workload_identity_pool_id
  workload_identity_pool_provider_id = "kubernetes"
  display_name                       = "Tokens de cuentas de servicio"

  attribute_mapping = {
    "google.subject" = "assertion.sub"
  }
  # Cualquier otro pod del clúster con un token válido queda fuera desde el intercambio
  attribute_condition = "assertion.sub == '${local.sujeto_jenkins}'"

  oidc {
    issuer_uri = var.emisor_cluster
    jwks_json  = var.jwks_cluster
  }
}

resource "google_service_account_iam_member" "jenkins_federado" {
  service_account_id = "projects/${var.proyecto}/serviceAccounts/${google_service_account.jenkins.email}"
  role               = "roles/iam.workloadIdentityUser"
  member             = "principal://iam.googleapis.com/${google_iam_workload_identity_pool.cluster.name}/subject/${local.sujeto_jenkins}"
}

output "cuenta_jenkins" {
  description = "Correo de la cuenta de servicio de Jenkins (CUENTA_SERVICIO de token-registro.sh)"
  value       = google_service_account.jenkins.email
}

output "audiencia_jenkins" {
  description = "Audiencia del token proyectado del agente y del intercambio en STS (AUDIENCIA de token-registro.sh)"
  value       = length(google_iam_workload_identity_pool_provider.cluster) == 0 ? null : "//iam.googleapis.com/${google_iam_workload_identity_pool_provider.cluster[0].name}"
}
