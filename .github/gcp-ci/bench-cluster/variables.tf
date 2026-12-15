# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.

variable "project_id" {
  description = "GCP project ID (reuses the wow-ci project and its VPC)"
  type        = string
}

variable "region" {
  description = "GCP region"
  type        = string
  default     = "us-central1"
}

variable "zone" {
  description = "Single GCP zone for compact placement (<0.2ms inter-VM RTT)"
  type        = string
  default     = "us-central1-c"
}

variable "network_name" {
  description = "Existing VPC network name"
  type        = string
  default     = "wow-ci-vpc"
}

variable "subnetwork_name" {
  description = "Existing VPC subnetwork name"
  type        = string
  default     = "wow-ci-subnet"
}

variable "runner_sa_email" {
  description = "Least-privilege service account email for benchmark VMs (e.g. wow-ci-runner-sa@<project>.iam.gserviceaccount.com)"
  type        = string
}

variable "runner_image_family" {
  description = "Golden GCE image family built by .github/gcp-ci/golden-image/build-image.sh"
  type        = string
  default     = "wow-ci-runner"
}

variable "cluster_name" {
  description = "Prefix for benchmark cluster resources"
  type        = string
  default     = "wow-bench"
}

variable "app_node_count" {
  description = "Number of dedicated Wow (or Axon) application server VMs (1 for single-node, 3 for E5 cluster)"
  type        = number
  default     = 3

  validation {
    condition     = var.app_node_count >= 1 && var.app_node_count <= 5
    error_message = "app_node_count must be between 1 and 5."
  }
}

variable "enable_bus" {
  description = "Provision a dedicated Kafka VM with Local NVMe SSD (set false for --no-bus / Axon comparisons)"
  type        = bool
  default     = true
}

variable "boot_disk_type" {
  description = "Boot disk type for cluster VMs (pd-balanced works on both c3 and c3d families)"
  type        = string
  default     = "pd-balanced"
}

variable "load_machine_type" {
  description = "On-demand machine type for the dedicated load generator VM (c3 uses separate quota from CI's c3d pool)"
  type        = string
  default     = "c3-standard-8"
}

variable "app_machine_type" {
  description = "On-demand machine type for each application server VM"
  type        = string
  default     = "c3-standard-8"
}

variable "store_machine_type" {
  description = "On-demand Local NVMe SSD machine type for the dedicated database VM (PostgreSQL or MongoDB)"
  type        = string
  default     = "c3-standard-8-lssd"
}

variable "bus_machine_type" {
  description = "On-demand Local NVMe SSD machine type for the dedicated Kafka VM"
  type        = string
  default     = "c3-standard-8-lssd"
}

variable "max_run_seconds" {
  description = "Hard GCP auto-delete backstop for all cluster VMs (default 3h) to prevent forgotten billing"
  type        = number
  default     = 10800

  validation {
    condition     = var.max_run_seconds >= 600 && var.max_run_seconds <= 28800
    error_message = "max_run_seconds must be between 600 (10m) and 28800 (8h)."
  }
}
