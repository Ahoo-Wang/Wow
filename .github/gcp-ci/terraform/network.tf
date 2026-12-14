# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.

locals {
  required_apis = [
    "cloudresourcemanager.googleapis.com",
    "compute.googleapis.com",
    "run.googleapis.com",
    "artifactregistry.googleapis.com",
    "secretmanager.googleapis.com",
    "pubsub.googleapis.com",
    "billingbudgets.googleapis.com",
    "iam.googleapis.com",
    "logging.googleapis.com",
    "cloudscheduler.googleapis.com",
  ]
}

resource "google_project_service" "apis" {
  for_each           = toset(local.required_apis)
  service            = each.value
  disable_on_destroy = false
}

# Dedicated VPC for the CI cache node and ephemeral Spot runners.
# Spot VMs use ephemeral external IPv4 addresses (Standard tier) rather than Cloud NAT
# to avoid Cloud NAT's ~$32/mo fixed gateway + per-GB processing fee on a $100/mo budget.
resource "google_compute_network" "ci" {
  name                    = "wow-ci-vpc"
  auto_create_subnetworks = false
  depends_on              = [google_project_service.apis]
}

resource "google_compute_subnetwork" "ci" {
  name                     = "wow-ci-subnet"
  ip_cidr_range            = "10.128.0.0/20"
  region                   = var.region
  network                  = google_compute_network.ci.id
  private_ip_google_access = true
}

# Static internal IP for the Gradle build cache node so VPC runners connect with $0 egress.
resource "google_compute_address" "cache_internal" {
  name         = "wow-ci-cache-internal"
  region       = var.region
  subnetwork   = google_compute_subnetwork.ci.id
  address_type = "INTERNAL"
  address      = "10.128.0.10"
}

# Optional Standard-tier external IP for the cache node (used for initial setup and optional public HTTPS).
resource "google_compute_address" "cache_external" {
  name         = "wow-ci-cache-external"
  region       = var.region
  address_type = "EXTERNAL"
  network_tier = "STANDARD"
}

# VPC runners (both PR and main) can ONLY read from the read-only HTTP proxy port (8080).
resource "google_compute_firewall" "cache_internal_read" {
  name    = "wow-ci-cache-internal-read"
  network = google_compute_network.ci.name

  allow {
    protocol = "tcp"
    ports    = ["8080"]
  }

  source_tags = ["wow-ci-runner"]
  target_tags = ["wow-ci-cache"]
}

# Only trusted main-branch cache-warmer runners receive the `wow-ci-cache-writer` tag
# and may write (HTTP PUT) to port 8081.
resource "google_compute_firewall" "cache_internal_write" {
  name    = "wow-ci-cache-internal-write"
  network = google_compute_network.ci.name

  allow {
    protocol = "tcp"
    ports    = ["8081"]
  }

  source_tags = ["wow-ci-cache-writer"]
  target_tags = ["wow-ci-cache"]
}

# Allow IAP SSH exclusively for admin maintenance (no open 0.0.0.0/0 SSH).
resource "google_compute_firewall" "iap_ssh" {
  name    = "wow-ci-iap-ssh"
  network = google_compute_network.ci.name

  allow {
    protocol = "tcp"
    ports    = ["22"]
  }

  source_ranges = ["35.235.240.0/20"]
  target_tags   = ["wow-ci-cache", "wow-ci-image-builder"]
}

# Optional public HTTPS (ports 80/443 for Caddy ACME) when exposing read-only cache to GitHub-hosted runners.
resource "google_compute_firewall" "cache_public_https" {
  count   = var.enable_public_cache_https && var.cache_domain != "" ? 1 : 0
  name    = "wow-ci-cache-public-https"
  network = google_compute_network.ci.name

  allow {
    protocol = "tcp"
    ports    = ["80", "443"]
  }

  source_ranges = ["0.0.0.0/0"]
  target_tags   = ["wow-ci-cache"]
}
