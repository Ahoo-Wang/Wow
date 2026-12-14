# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.

# Automatic budget circuit breaker: when monthly GCP spend reaches `var.budget_disable_threshold`
# (default 90% of $90 = $81), Pub/Sub triggers Cloud Run `/budget-alert`, which clears the
# GitHub repository runner variables so CI falls back seamlessly to free `ubuntu-latest`.

resource "google_pubsub_topic" "budget_alerts" {
  count      = var.billing_account_id != "" ? 1 : 0
  name       = "wow-ci-budget-alerts"
  depends_on = [google_project_service.apis]
}

resource "google_service_account" "budget_invoker" {
  count        = var.billing_account_id != "" ? 1 : 0
  account_id   = "wow-ci-budget-invoker-sa"
  display_name = "Wow CI Budget Pub/Sub Invoker"
  depends_on   = [google_project_service.apis]
}

resource "google_cloud_run_v2_service_iam_member" "budget_invoker" {
  count    = var.billing_account_id != "" ? 1 : 0
  project  = var.project_id
  location = var.region
  name     = google_cloud_run_v2_service.dispatcher.name
  role     = "roles/run.invoker"
  member   = "serviceAccount:${google_service_account.budget_invoker[0].email}"
}

resource "google_pubsub_subscription" "budget_to_dispatcher" {
  count = var.billing_account_id != "" ? 1 : 0
  name  = "wow-ci-budget-to-dispatcher"
  topic = google_pubsub_topic.budget_alerts[0].id

  push_config {
    push_endpoint = "${google_cloud_run_v2_service.dispatcher.uri}/budget-alert"
    oidc_token {
      service_account_email = google_service_account.budget_invoker[0].email
    }
  }
}

resource "google_billing_budget" "ci_monthly" {
  count           = var.billing_account_id != "" ? 1 : 0
  billing_account = var.billing_account_id
  display_name    = "Wow CI Monthly Credit Guard"

  budget_filter {
    projects               = ["projects/${var.project_id}"]
    credit_types_treatment = "EXCLUDE_ALL_CREDITS"
  }

  amount {
    specified_amount {
      currency_code = "USD"
      units         = tostring(var.monthly_budget_usd)
    }
  }

  threshold_rules {
    threshold_percent = 0.50
  }
  threshold_rules {
    threshold_percent = 0.80
  }
  threshold_rules {
    threshold_percent = var.budget_disable_threshold
  }
  threshold_rules {
    threshold_percent = 0.95
  }

  all_updates_rule {
    pubsub_topic                     = google_pubsub_topic.budget_alerts[0].id
    schema_version                   = "1.0"
    disable_default_iam_recipients   = false
  }
}
