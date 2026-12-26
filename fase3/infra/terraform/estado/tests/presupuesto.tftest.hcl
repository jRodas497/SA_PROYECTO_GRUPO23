# Presupuesto del proyecto (T12), con el proveedor simulado: sin credenciales ni costo.
mock_provider "google" {
  override_data {
    target = data.google_project.este
    values = { number = "123456789012" }
  }
}

variables {
  proyecto = "proyecto-de-prueba"
}

run "sin_cuenta_de_facturacion_no_crea_presupuesto" {
  command = plan

  assert {
    condition     = length(google_billing_budget.proyecto) == 0
    error_message = "Sin cuenta_facturacion el presupuesto se crea a mano en la consola"
  }
}

run "mide_el_gasto_del_proyecto_desde_la_fase_3" {
  command = plan

  variables {
    cuenta_facturacion = "0A1B2C-3D4E5F-6A7B8C"
  }

  assert {
    condition     = google_billing_budget.proyecto[0].billing_account == "0A1B2C-3D4E5F-6A7B8C"
    error_message = "El presupuesto vive en la cuenta de facturación del proyecto"
  }
  assert {
    condition     = google_billing_budget.proyecto[0].budget_filter[0].projects == toset(["projects/123456789012"])
    error_message = "Solo cuenta el gasto de este proyecto, por su número"
  }
  assert {
    condition     = google_billing_budget.proyecto[0].budget_filter[0].credit_types_treatment == "EXCLUDE_ALL_CREDITS"
    error_message = "Con la prueba gratuita los créditos dejan el gasto neto en cero: hay que medir el gasto sin descontarlos"
  }
  assert {
    condition = (
      google_billing_budget.proyecto[0].budget_filter[0].custom_period[0].start_date[0].year == 2026 &&
      google_billing_budget.proyecto[0].budget_filter[0].custom_period[0].start_date[0].month == 12 &&
      google_billing_budget.proyecto[0].budget_filter[0].custom_period[0].start_date[0].day == 22
    )
    error_message = "El periodo empieza en H0 (22/12): el gasto de la Fase 2 no cuenta"
  }
  assert {
    condition     = google_billing_budget.proyecto[0].amount[0].specified_amount[0].units == "150"
    error_message = "El monto por defecto es 150 en la moneda de la cuenta"
  }
}

run "avisa_antes_de_agotar_el_monto" {
  command = plan

  variables {
    cuenta_facturacion = "0A1B2C-3D4E5F-6A7B8C"
  }

  assert {
    condition = [
      for r in google_billing_budget.proyecto[0].threshold_rules : r.threshold_percent if r.spend_basis == "CURRENT_SPEND"
    ] == [0.25, 0.5, 0.75, 0.9, 1]
    error_message = "Avisos por gasto real al 25, 50, 75, 90 y 100 %"
  }
  assert {
    condition = [
      for r in google_billing_budget.proyecto[0].threshold_rules : r.threshold_percent if r.spend_basis == "FORECASTED_SPEND"
    ] == [1]
    error_message = "Aviso extra cuando el pronóstico llega al 100 %"
  }
}

run "sin_correos_avisa_solo_a_facturacion" {
  command = plan

  variables {
    cuenta_facturacion = "0A1B2C-3D4E5F-6A7B8C"
  }

  assert {
    condition     = length(google_monitoring_notification_channel.correo) == 0 && length(google_billing_budget.proyecto[0].all_updates_rule) == 0
    error_message = "Sin correos quedan los avisos por defecto: administradores y usuarios de la cuenta de facturación"
  }
}

run "con_correos_avisa_tambien_al_equipo" {
  command = apply

  variables {
    cuenta_facturacion = "0A1B2C-3D4E5F-6A7B8C"
    correos_avisos     = ["integrante1@example.com", "integrante2@example.com"]
  }

  assert {
    condition     = length(google_monitoring_notification_channel.correo) == 2 && alltrue([for c in google_monitoring_notification_channel.correo : c.type == "email"])
    error_message = "Un canal de correo de Monitoring por persona"
  }
  assert {
    condition     = google_monitoring_notification_channel.correo["integrante2@example.com"].labels.email_address == "integrante2@example.com"
    error_message = "Cada canal manda a su propio correo"
  }
  assert {
    condition = (
      toset(google_billing_budget.proyecto[0].all_updates_rule[0].monitoring_notification_channels) ==
      toset([for c in google_monitoring_notification_channel.correo : c.id])
    )
    error_message = "El presupuesto avisa por todos los canales del equipo"
  }
  assert {
    condition = (
      !google_billing_budget.proyecto[0].all_updates_rule[0].disable_default_iam_recipients &&
      google_billing_budget.proyecto[0].all_updates_rule[0].enable_project_level_recipients
    )
    error_message = "Además siguen avisando a facturación y a los propietarios del proyecto"
  }
}

run "rechaza_correo_mal_escrito" {
  command = plan

  variables {
    correos_avisos = ["integrante1"]
  }

  expect_failures = [var.correos_avisos]
}

run "rechaza_mas_de_cinco_correos" {
  command = plan

  variables {
    correos_avisos = ["a@example.com", "b@example.com", "c@example.com", "d@example.com", "e@example.com", "f@example.com"]
  }

  expect_failures = [var.correos_avisos]
}

run "rechaza_cuenta_mal_escrita" {
  command = plan

  variables {
    cuenta_facturacion = "mi-cuenta"
  }

  expect_failures = [var.cuenta_facturacion]
}

run "rechaza_fecha_de_inicio_mal_escrita" {
  command = plan

  variables {
    cuenta_facturacion = "0A1B2C-3D4E5F-6A7B8C"
    presupuesto_desde  = "22/12/2026"
  }

  expect_failures = [var.presupuesto_desde]
}

run "rechaza_monto_cero" {
  command = plan

  variables {
    cuenta_facturacion = "0A1B2C-3D4E5F-6A7B8C"
    presupuesto_monto  = 0
  }

  expect_failures = [var.presupuesto_monto]
}
