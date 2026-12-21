# Presupuesto y avisos de facturación del proyecto (T12). Va en el arranque y no en produccion: existe antes del
# primer gasto y sobrevive a destruir y recrear produccion. Diseño: fase3/docs/registro-iam-y-costos.md.
#
# Un presupuesto solo avisa por correo: no apaga nada ni corta el gasto.
# La API de presupuestos exige un proyecto de cuota. Con credenciales de usuario (gcloud auth application-default login),
# aplicar con: USER_PROJECT_OVERRIDE=true GOOGLE_BILLING_PROJECT=<proyecto> terraform apply

variable "cuenta_facturacion" {
  description = "Id de la cuenta de facturación (XXXXXX-XXXXXX-XXXXXX). null: el presupuesto se crea a mano en la consola"
  type        = string
  default     = null

  validation {
    condition     = var.cuenta_facturacion == null || can(regex("^[0-9A-F]{6}-[0-9A-F]{6}-[0-9A-F]{6}$", var.cuenta_facturacion))
    error_message = "La cuenta de facturación tiene la forma XXXXXX-XXXXXX-XXXXXX (gcloud billing accounts list)."
  }
}

variable "presupuesto_monto" {
  description = "Monto del presupuesto en la moneda de la cuenta de facturación; lo ideal es el saldo de créditos que queda"
  type        = number
  default     = 150

  validation {
    condition     = var.presupuesto_monto > 0
    error_message = "El monto del presupuesto debe ser mayor que cero."
  }
}

variable "presupuesto_desde" {
  description = "Fecha (AAAA-MM-DD) desde la que se suma el gasto; por defecto H0 de la Fase 3"
  type        = string
  default     = "2026-12-22"

  validation {
    condition     = can(formatdate("YYYY-MM-DD", "${var.presupuesto_desde}T00:00:00Z"))
    error_message = "La fecha de inicio del presupuesto tiene la forma AAAA-MM-DD."
  }
}

variable "correos_avisos" {
  description = "Correos del equipo que reciben los avisos del presupuesto (máximo 5, uno por canal)"
  type        = list(string)
  default     = []

  validation {
    condition     = length(var.correos_avisos) <= 5 && alltrue([for c in var.correos_avisos : can(regex("^[^@[:space:]]+@[^@[:space:]]+\\.[^@[:space:]]+$", c))])
    error_message = "Hasta 5 correos (el límite de canales de un presupuesto), cada uno con la forma usuario@dominio."
  }
}

locals {
  # Avisos por gasto real; el pronóstico al 100 % se agrega aparte
  umbrales_presupuesto = [0.25, 0.5, 0.75, 0.9, 1]
  inicio_presupuesto   = [for parte in split("-", var.presupuesto_desde) : tonumber(parte)]
}

# El filtro del presupuesto pide el número del proyecto, no su id
data "google_project" "este" {
  count      = var.cuenta_facturacion == null ? 0 : 1
  project_id = var.proyecto
}

resource "google_billing_budget" "proyecto" {
  count      = var.cuenta_facturacion == null ? 0 : 1
  depends_on = [google_project_service.api]

  billing_account = var.cuenta_facturacion
  display_name    = "Ticketera fase 3"

  budget_filter {
    projects = ["projects/${data.google_project.este[0].number}"]
    # Con INCLUDE_ALL_CREDITS (el valor por defecto) los créditos de la prueba gratuita dejan el gasto en cero
    # y nunca llega un aviso. Se mide el gasto bruto, que es lo que consume el saldo de créditos.
    credit_types_treatment = "EXCLUDE_ALL_CREDITS"

    # Desde H0 y sin fecha de fin: el gasto de la Fase 2 no cuenta y el periodo no se reinicia el 1 de enero
    custom_period {
      start_date {
        year  = local.inicio_presupuesto[0]
        month = local.inicio_presupuesto[1]
        day   = local.inicio_presupuesto[2]
      }
    }
  }

  # Sin currency_code: se usa la moneda de la cuenta de facturación (si se pusiera, tendría que coincidir)
  amount {
    specified_amount {
      units = tostring(var.presupuesto_monto)
    }
  }

  dynamic "threshold_rules" {
    for_each = local.umbrales_presupuesto
    content {
      threshold_percent = threshold_rules.value
      spend_basis       = "CURRENT_SPEND"
    }
  }

  threshold_rules {
    threshold_percent = 1
    spend_basis       = "FORECASTED_SPEND"
  }

  # Sin esta regla avisan solo los administradores y usuarios de la cuenta de facturación. La regla exige
  # al menos un canal, así que solo existe si hay correos; entonces avisa también a los propietarios del proyecto.
  dynamic "all_updates_rule" {
    for_each = length(var.correos_avisos) > 0 ? [1] : []
    content {
      monitoring_notification_channels = [for c in google_monitoring_notification_channel.correo : c.id]
      disable_default_iam_recipients   = false
      enable_project_level_recipients  = true
    }
  }
}

# Un canal de correo por persona del equipo. Las direcciones van en terraform.tfvars, que no se sube a Git.
resource "google_monitoring_notification_channel" "correo" {
  for_each   = var.cuenta_facturacion == null ? toset([]) : toset(var.correos_avisos)
  depends_on = [google_project_service.api]

  display_name = "Presupuesto fase 3: ${each.value}"
  type         = "email"
  labels = {
    email_address = each.value
  }
}

output "presupuesto" {
  description = "Nombre del presupuesto en la consola de facturación; null si se crea a mano"
  value       = one(google_billing_budget.proyecto[*].display_name)
}
