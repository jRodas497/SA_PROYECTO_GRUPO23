variable "proyecto" {
  description = "Id del proyecto de GCP"
  type        = string
}

variable "region" {
  description = "Región del bucket. us-central1 entra en la capa gratuita de Cloud Storage"
  type        = string
  default     = "us-central1"
}

variable "nombre_bucket" {
  description = "Nombre global y único del bucket; por defecto <proyecto>-tfstate"
  type        = string
  default     = null
}
