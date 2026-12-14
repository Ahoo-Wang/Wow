# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.

variable "project_id" {
  description = "Google Cloud project ID hosting the Wow CI accelerator."
  type        = string
}

variable "region" {
  description = "Primary GCP region (us-central1 has the lowest Spot pricing and good latency to GitHub Actions)."
  type        = string
  default     = "us-central1"
}

variable "zone" {
  description = "Default zone for the cache node and golden image builds."
  type        = string
  default     = "us-central1-a"
}

variable "runner_zones" {
  description = "Fallback list of zones in var.region for ephemeral Spot VMs (reduces capacity exhaustion)."
  type        = list(string)
  default     = ["us-central1-a", "us-central1-b", "us-central1-c", "us-central1-f"]
}

variable "github_owner" {
  description = "GitHub repository owner (must match exact repository to prevent unauthorized runner usage)."
  type        = string
  default     = "Ahoo-Wang"
}

variable "github_repo" {
  description = "GitHub repository name."
  type        = string
  default     = "Wow"
}

variable "github_app_id" {
  description = "GitHub App ID used to mint single-use JIT runner tokens and toggle repo variables on budget alerts."
  type        = string
}

variable "github_app_installation_id" {
  description = "GitHub App installation ID on github_owner/github_repo."
  type        = string
}

variable "billing_account_id" {
  description = "Optional GCP Billing Account ID (format XXXXXX-XXXXXX-XXXXXX) to attach the automatic budget circuit breaker. Leave empty to skip budget creation."
  type        = string
  default     = ""
}

variable "monthly_budget_usd" {
  description = "Monthly GCP spend budget in USD (keep under the $100/mo Google AI Ultra Developer credit)."
  type        = number
  default     = 90
}

variable "budget_disable_threshold" {
  description = "Fraction of monthly_budget_usd (0.0-1.0) at which the dispatcher disables GitHub GCP runner variables."
  type        = number
  default     = 0.90
}

variable "cache_machine_type" {
  description = "GCE machine type for the shared Gradle remote build cache node."
  type        = string
  default     = "e2-small"
}

variable "cache_disk_size_gb" {
  description = "Persistent disk size (GB) for bazel-remote Gradle build cache storage."
  type        = number
  default     = 100
}

variable "cache_domain" {
  description = "Optional public domain pointing to the cache node external IP for HTTPS (Caddy ACME). Leave empty for VPC-internal-only cache ($0 egress)."
  type        = string
  default     = ""
}

variable "cache_basic_auth_user" {
  description = "Optional HTTP Basic Auth username for external HTTPS cache writes (Phase 1 from ubuntu-latest)."
  type        = string
  default     = "wow-ci"
}

variable "cache_basic_auth_bcrypt" {
  description = "Optional bcrypt hash (caddy hash-password) for external HTTPS cache writes. Leave empty to disable public HTTPS writes."
  type        = string
  default     = ""
  sensitive   = true
}

variable "max_concurrent_runners" {
  description = "Hard upper bound on concurrent ephemeral GCP runner VMs to prevent runaway spend."
  type        = number
  default     = 15
}

variable "runner_image_family" {
  description = "GCE custom image family built by golden-image/build-image.sh."
  type        = string
  default     = "wow-ci-runner"
}

variable "dispatcher_image" {
  description = "Container image URI for the Cloud Run dispatcher (built from .github/gcp-ci/dispatcher into Artifact Registry)."
  type        = string
}

variable "enable_public_cache_https" {
  description = "Expose port 80/443 on the cache node for Caddy HTTPS when cache_domain is configured."
  type        = bool
  default     = false
}
