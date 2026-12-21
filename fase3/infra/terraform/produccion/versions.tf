terraform {
  required_version = ">= 1.9"

  required_providers {
    google = {
      source  = "hashicorp/google"
      version = "~> 8.12"
    }
  }

  # Estado remoto en el bucket que crea ../estado. Bucket y prefijo van en estado.gcs.tfbackend:
  #   terraform init -backend-config=estado.gcs.tfbackend
  backend "gcs" {}
}
