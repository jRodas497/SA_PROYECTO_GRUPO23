output "bucket" {
  description = "Bucket donde vive el estado de produccion"
  value       = google_storage_bucket.estado.name
}

output "backend_produccion" {
  description = "Contenido de produccion/estado.gcs.tfbackend (terraform output -raw backend_produccion)"
  value       = "bucket = \"${google_storage_bucket.estado.name}\"\nprefix = \"produccion\"\n"
}
