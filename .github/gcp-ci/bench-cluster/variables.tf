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

variable "bench_phase" {
  description = "Benchmark campaign phase label (wow-bench-phase) for cost attribution"
  type        = string
  default     = "adhoc"

  validation {
    condition     = can(regex("^[a-z0-9_-]{1,63}$", var.bench_phase))
    error_message = "bench_phase must be a valid GCP label value (1-63 lowercase letters, digits, underscores, or hyphens)."
  }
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

variable "store_node_count" {
  description = "Number of dedicated database VMs (1 for single-node PG/Mongo, 2 for PG Primary + Sync Standby, 3 for Mongo RS)"
  type        = number
  default     = 1

  validation {
    condition     = var.store_node_count >= 1 && var.store_node_count <= 3
    error_message = "store_node_count must be between 1 and 3."
  }
}

variable "store_disk_mode" {
  description = "Storage mode for database VMs: 'lssd' (Local NVMe SSD RAID-0) or 'hyperdisk' (Hyperdisk Balanced calibration)"
  type        = string
  default     = "lssd"

  validation {
    condition     = contains(["lssd", "hyperdisk"], var.store_disk_mode)
    error_message = "store_disk_mode must be 'lssd' or 'hyperdisk'."
  }
}

variable "store_hyperdisk_size_gb" {
  description = "Size in GiB for each attached Hyperdisk Balanced volume when store_disk_mode = 'hyperdisk'"
  type        = number
  default     = 200

  validation {
    condition     = var.store_hyperdisk_size_gb >= 50 && var.store_hyperdisk_size_gb <= 4096
    error_message = "store_hyperdisk_size_gb must be between 50 and 4096."
  }
}

variable "store_hyperdisk_iops" {
  description = "Provisioned IOPS for each attached Hyperdisk Balanced volume when store_disk_mode = 'hyperdisk'"
  type        = number
  default     = 10000

  validation {
    condition     = var.store_hyperdisk_iops >= 3000 && var.store_hyperdisk_iops <= 160000
    error_message = "store_hyperdisk_iops must be between 3000 and 160000."
  }
}

variable "store_hyperdisk_throughput_mb" {
  description = "Provisioned throughput in MB/s for each attached Hyperdisk Balanced volume when store_disk_mode = 'hyperdisk'"
  type        = number
  default     = 500

  validation {
    condition     = var.store_hyperdisk_throughput_mb >= 140 && var.store_hyperdisk_throughput_mb <= 2400
    error_message = "store_hyperdisk_throughput_mb must be between 140 and 2400."
  }
}

variable "enable_bus" {
  description = "Backward-compatible toggle to provision Kafka VMs (set false or bus_node_count = 0 for --no-bus / Axon comparisons)"
  type        = bool
  default     = true
}

variable "bus_node_count" {
  description = "Number of dedicated KRaft Kafka VMs (0 for --no-bus/Axon, 1 for single broker, 3 for 3-broker RF=3 cluster)"
  type        = number
  default     = 1

  validation {
    condition     = var.bus_node_count >= 0 && var.bus_node_count <= 3
    error_message = "bus_node_count must be between 0 and 3."
  }
}

variable "enable_aux" {
  description = "Provision a dedicated auxiliary VM with Local NVMe SSD for Elasticsearch 9.2.6 or ClickHouse 25.3"
  type        = bool
  default     = false
}

variable "boot_disk_type" {
  description = "Boot disk type for cluster VMs (pd-balanced works on both c3 and c3d families)"
  type        = string
  default     = "pd-balanced"
}

variable "load_machine_type" {
  description = "On-demand machine type for the dedicated load generator VM (c3 uses separate quota from CI's c3d pool)"
  type        = string
  default     = "c3-highcpu-22"
}

variable "app_machine_type" {
  description = "On-demand machine type for each application server VM"
  type        = string
  default     = "c3-standard-8"
}

variable "store_machine_type" {
  description = "On-demand machine type for each database VM (use c3-standard-8-lssd or c3-standard-22-lssd for lssd; c3-standard-8 for hyperdisk)"
  type        = string
  default     = "c3-standard-8-lssd"
}

variable "bus_machine_type" {
  description = "On-demand Local NVMe SSD machine type for each Kafka VM"
  type        = string
  default     = "c3-standard-8-lssd"
}

variable "aux_machine_type" {
  description = "On-demand Local NVMe SSD machine type for the auxiliary Elasticsearch / ClickHouse VM"
  type        = string
  default     = "c3-standard-8-lssd"
}

variable "intra_ssh_public_key" {
  description = "Ephemeral OpenSSH public key installed for local user 'wowbench' on every cluster VM for VPC-internal orchestration (OS Login + IAP SSH stay enabled for operators)"
  type        = string
  default     = ""
}

variable "max_run_seconds" {
  description = "Hard GCP auto-delete backstop for all cluster VMs (default 3h, max 4h) to prevent forgotten billing"
  type        = number
  default     = 10800

  validation {
    condition     = var.max_run_seconds >= 600 && var.max_run_seconds <= 14400
    error_message = "max_run_seconds must be between 600 (10m) and 14400 (4h)."
  }
}
