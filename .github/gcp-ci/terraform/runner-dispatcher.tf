# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.

# Least-privilege Service Account attached to ephemeral Spot runner VMs. A job on
# the VM holds its token (cloud-platform scope), so it is granted on no project:
# it reads the two pull-through mirrors alone, and writes no log entry. The guest
# agent's copy of the startup script's output is therefore not shipped to Cloud
# Logging; the VM's serial port output keeps it.
resource "google_service_account" "runner" {
  account_id   = "wow-ci-runner-sa"
  display_name = "Wow Ephemeral CI Runner VM"
  depends_on   = [google_project_service.apis]
}

resource "google_artifact_registry_repository_iam_member" "runner_dockerhub_mirror" {
  project    = var.project_id
  location   = google_artifact_registry_repository.dockerhub_mirror.location
  repository = google_artifact_registry_repository.dockerhub_mirror.name
  role       = "roles/artifactregistry.reader"
  member     = "serviceAccount:${google_service_account.runner.email}"
}

resource "google_artifact_registry_repository_iam_member" "runner_ghcr_mirror" {
  project    = var.project_id
  location   = google_artifact_registry_repository.ghcr_mirror.location
  repository = google_artifact_registry_repository.ghcr_mirror.name
  role       = "roles/artifactregistry.reader"
  member     = "serviceAccount:${google_service_account.runner.email}"
}

# Service Account for the Cloud Run webhook dispatcher.
resource "google_service_account" "dispatcher" {
  account_id   = "wow-ci-dispatcher-sa"
  display_name = "Wow CI Cloud Run Runner Dispatcher"
  depends_on   = [google_project_service.apis]
}

# What the dispatcher does with Compute Engine, and no more: create a runner VM
# (its boot disk from the golden image family, on the CI subnet with an external
# address, as the runner service account), wait on that zone operation, list,
# and delete it with its boot disk. Not `roles/compute.instanceAdmin.v1`, which also stops, starts and
# rewrites the metadata of every instance in the project, the cache node's
# included.
resource "google_project_iam_custom_role" "dispatcher" {
  role_id     = "wowCiDispatcher"
  title       = "Wow CI dispatcher"
  description = "Creates, lists and deletes the wow-ci-job-* runner VMs only."
  permissions = [
    "compute.disks.create",
    "compute.disks.delete",
    "compute.images.getFromFamily",
    "compute.images.useReadOnly",
    "compute.instances.create",
    "compute.instances.delete",
    "compute.instances.list",
    "compute.instances.setLabels",
    "compute.instances.setMetadata",
    "compute.instances.setServiceAccount",
    "compute.instances.setTags",
    "compute.subnetworks.use",
    "compute.subnetworks.useExternalIp",
    "compute.zoneOperations.get",
  ]
}

# An instance or a disk is reached only when its name is a runner VM's
# (`wow-ci-job-<job id>`, whose boot disk takes the VM's name); images,
# subnetworks, operations and the project-level list are not named so.
resource "google_project_iam_member" "dispatcher_compute" {
  project = var.project_id
  role    = google_project_iam_custom_role.dispatcher.id
  member  = "serviceAccount:${google_service_account.dispatcher.email}"
  condition {
    title       = "wow-ci-job-instances-only"
    description = "Instances and disks named wow-ci-job-* alone."
    expression  = <<-EOT
      (resource.type != "compute.googleapis.com/Instance" && resource.type != "compute.googleapis.com/Disk") ||
      resource.name.extract("/instances/{name}").startsWith("wow-ci-job-") ||
      resource.name.extract("/disks/{name}").startsWith("wow-ci-job-")
    EOT
  }
}

resource "google_service_account_iam_member" "dispatcher_act_as_runner" {
  service_account_id = google_service_account.runner.name
  role               = "roles/iam.serviceAccountUser"
  member             = "serviceAccount:${google_service_account.dispatcher.email}"
}

# Secret Manager entries (populate secret versions via `gcloud secrets versions add`).
resource "google_secret_manager_secret" "github_webhook_secret" {
  secret_id = "wow-ci-github-webhook-secret"
  replication {
    auto {}
  }
  depends_on = [google_project_service.apis]
}

resource "google_secret_manager_secret" "github_app_private_key" {
  secret_id = "wow-ci-github-app-private-key"
  replication {
    auto {}
  }
  depends_on = [google_project_service.apis]
}

resource "google_secret_manager_secret_iam_member" "dispatcher_webhook_secret" {
  secret_id = google_secret_manager_secret.github_webhook_secret.id
  role      = "roles/secretmanager.secretAccessor"
  member    = "serviceAccount:${google_service_account.dispatcher.email}"
}

resource "google_secret_manager_secret_iam_member" "dispatcher_app_key" {
  secret_id = google_secret_manager_secret.github_app_private_key.id
  role      = "roles/secretmanager.secretAccessor"
  member    = "serviceAccount:${google_service_account.dispatcher.email}"
}

data "google_project" "this" {}

# A runner VM's registration is kept in a secret of its own (`wow-ci-jit-<job>`,
# deleted when handed, or after an hour), which only the dispatcher reads: it
# hands it once to the VM whose identity token names it (`/registration`). The
# runner service account has no Secret Manager access.
resource "google_project_iam_custom_role" "dispatcher_registration_create" {
  role_id     = "wowCiRegistrationCreate"
  title       = "Wow CI runner registration create"
  description = "Creates the secret that holds a runner VM's registration."
  permissions = ["secretmanager.secrets.create"]
}

resource "google_project_iam_custom_role" "dispatcher_registrations" {
  role_id     = "wowCiRegistrations"
  title       = "Wow CI runner registrations"
  description = "Stores, reads and deletes a runner VM's registration."
  permissions = [
    "secretmanager.secrets.delete",
    "secretmanager.versions.access",
    "secretmanager.versions.add",
  ]
}

resource "google_project_iam_member" "dispatcher_registration_create" {
  project = var.project_id
  role    = google_project_iam_custom_role.dispatcher_registration_create.id
  member  = "serviceAccount:${google_service_account.dispatcher.email}"
}

# The registrations' secrets alone, not the webhook secret or the App's key,
# which the dispatcher reads by their own grants above.
resource "google_project_iam_member" "dispatcher_registrations" {
  project = var.project_id
  role    = google_project_iam_custom_role.dispatcher_registrations.id
  member  = "serviceAccount:${google_service_account.dispatcher.email}"
  condition {
    title       = "wow-ci-jit-secrets-only"
    description = "Secrets named wow-ci-jit-* alone."
    expression  = "resource.name.startsWith(\"projects/${data.google_project.this.number}/secrets/wow-ci-jit-\")"
  }
}

# Dedicated identity for Cloud Scheduler periodic reconciliation (sweeps TERMINATED VMs & drains empty slots).
resource "google_service_account" "reconcile_invoker" {
  account_id   = "wow-ci-reconcile-sa"
  display_name = "Wow CI Periodic Reconciler"
  depends_on   = [google_project_service.apis]
}

# Scale-to-zero Cloud Run v2 service ($0 idle cost, within free tier).
resource "google_cloud_run_v2_service" "dispatcher" {
  name     = "wow-ci-dispatcher"
  location = var.region
  ingress  = "INGRESS_TRAFFIC_ALL"

  template {
    service_account = google_service_account.dispatcher.email
    timeout         = "180s"

    # Single instance (max 80 concurrent requests) keeps in-process capacity
    # reservations and coalesced draining globally consistent under webhook bursts.
    scaling {
      min_instance_count = 0
      max_instance_count = 1
    }

    containers {
      image = var.dispatcher_image

      resources {
        limits = {
          cpu    = "1"
          memory = "512Mi"
        }
        cpu_idle = true
      }

      env {
        name  = "GCP_PROJECT_ID"
        value = var.project_id
      }
      env {
        name  = "GCP_REGION"
        value = var.region
      }
      env {
        name  = "GCP_RUNNER_ZONES"
        value = join(",", var.runner_zones)
      }
      env {
        name  = "GCP_SUBNETWORK"
        value = google_compute_subnetwork.ci.self_link
      }
      env {
        name  = "GCP_RUNNER_SA_EMAIL"
        value = google_service_account.runner.email
      }
      env {
        name  = "GCP_RUNNER_IMAGE_FAMILY"
        value = var.runner_image_family
      }
      env {
        name  = "CACHE_INTERNAL_READ_URL"
        value = "http://${google_compute_address.cache_internal.address}:8080/cache/"
      }
      env {
        name  = "CACHE_INTERNAL_WRITE_URL"
        value = "http://${google_compute_address.cache_internal.address}:8081/cache/"
      }
      env {
        name  = "ALLOWED_REPOSITORY"
        value = "${var.github_owner}/${var.github_repo}"
      }
      env {
        name  = "GITHUB_APP_ID"
        value = var.github_app_id
      }
      env {
        name  = "GITHUB_APP_INSTALLATION_ID"
        value = var.github_app_installation_id
      }
      env {
        name  = "MAX_CONCURRENT_RUNNERS"
        value = tostring(var.max_concurrent_runners)
      }
      env {
        name  = "BUDGET_DISABLE_THRESHOLD"
        value = tostring(var.budget_disable_threshold)
      }
      env {
        name  = "BUDGET_INVOKER_SA_EMAIL"
        value = var.billing_account_id != "" ? google_service_account.budget_invoker[0].email : ""
      }
      env {
        name  = "RECONCILE_INVOKER_SA_EMAIL"
        value = google_service_account.reconcile_invoker.email
      }
      # This service's own `/registration`, at its deterministic URL: the
      # audience of the identity token a runner VM asks with.
      env {
        name  = "RUNNER_REGISTRATION_URL"
        value = "https://wow-ci-dispatcher-${data.google_project.this.number}.${var.region}.run.app/registration"
      }
      env {
        name = "GITHUB_WEBHOOK_SECRET"
        value_source {
          secret_key_ref {
            secret  = google_secret_manager_secret.github_webhook_secret.secret_id
            version = "latest"
          }
        }
      }
      env {
        name = "GITHUB_APP_PRIVATE_KEY"
        value_source {
          secret_key_ref {
            secret  = google_secret_manager_secret.github_app_private_key.secret_id
            version = "latest"
          }
        }
      }
    }
  }

  depends_on = [
    google_project_service.apis,
    google_secret_manager_secret_iam_member.dispatcher_webhook_secret,
    google_secret_manager_secret_iam_member.dispatcher_app_key,
  ]
}

# GitHub webhooks authenticate via HMAC-SHA256 signature verified in server.mjs.
resource "google_cloud_run_v2_service_iam_member" "dispatcher_public" {
  project  = var.project_id
  location = var.region
  name     = google_cloud_run_v2_service.dispatcher.name
  role     = "roles/run.invoker"
  member   = "allUsers"
}

# Periodic 2-minute reconciler: sweeps TERMINATED VMs and fills any idle capacity slots
# left behind after transient quota limits or cancelled workflow runs.
resource "google_cloud_scheduler_job" "dispatcher_reconcile" {
  name             = "wow-ci-dispatcher-reconcile"
  region           = var.region
  description      = "Sweep TERMINATED runner VMs and drain queued GCP CI jobs into free slots"
  schedule         = "*/2 * * * *"
  time_zone        = "Etc/UTC"
  attempt_deadline = "120s"

  http_target {
    http_method = "POST"
    uri         = "${google_cloud_run_v2_service.dispatcher.uri}/reconcile"
    oidc_token {
      service_account_email = google_service_account.reconcile_invoker.email
    }
  }

  depends_on = [
    google_project_service.apis,
    google_cloud_run_v2_service.dispatcher,
  ]
}
