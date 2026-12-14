# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.

output "webhook_url" {
  description = "Configure this URL in GitHub Repo Settings -> Webhooks (event: workflow_job, content-type: application/json)."
  value       = "${google_cloud_run_v2_service.dispatcher.uri}/webhook"
}

output "cache_internal_read_url" {
  description = "VPC-internal read-only Gradle Build Cache URL ($0 egress, injected automatically into trusted CI runners)."
  value       = "http://${google_compute_address.cache_internal.address}:8080/cache/"
}

output "cache_internal_write_url" {
  description = "VPC-internal read-write Gradle Build Cache URL ($0 egress, firewalled to main cache-warmer runners)."
  value       = "http://${google_compute_address.cache_internal.address}:8081/cache/"
}

output "cache_external_ip" {
  description = "External Standard-tier IP of the cache node (point var.cache_domain A record here if enabling public HTTPS)."
  value       = google_compute_address.cache_external.address
}

output "dockerhub_mirror_url" {
  description = "Artifact Registry Docker Hub pull-through mirror base URL."
  value       = "${var.region}-docker.pkg.dev/${var.project_id}/${google_artifact_registry_repository.dockerhub_mirror.repository_id}"
}

output "ghcr_mirror_url" {
  description = "Artifact Registry GHCR pull-through mirror base URL."
  value       = "${var.region}-docker.pkg.dev/${var.project_id}/${google_artifact_registry_repository.ghcr_mirror.repository_id}"
}

output "github_activation_commands" {
  description = "Run these `gh` commands to enable GCP CI acceleration; delete the variables at any time to fall back to ubuntu-latest."
  value       = <<-EOT
    gh variable set WOW_GCP_RUNNER_HEAVY --body "gcp-c3d-16"
    gh variable set WOW_GCP_RUNNER_MEDIUM --body "gcp-c3d-8"
    gh variable set WOW_GCP_RUNNER_BENCH --body "gcp-c3d-8-ondemand"
    gh variable set WOW_GCP_CACHE_WARM_ENABLED --body "true"
    # Optional (only if you enabled var.cache_domain for GitHub-hosted runner fallback):
    # gh variable set WOW_GRADLE_CACHE_URL --body "https://${var.cache_domain}/cache/"
  EOT
}
