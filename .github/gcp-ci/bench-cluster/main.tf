# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.

data "google_compute_network" "ci" {
  name = var.network_name
}

data "google_compute_subnetwork" "ci" {
  name   = var.subnetwork_name
  region = var.region
}

locals {
  cluster_tag = "${var.cluster_name}-cluster"

  common_labels = {
    wow-bench-cluster = var.cluster_name
    managed-by        = "terraform"
  }

  # Startup script for JVM nodes (load generator & app servers): quiesces background OS
  # updates, raises file-descriptor ulimits, and installs Temurin JDK 25 into /usr/lib/jvm/temurin-25.
  jvm_startup_script = <<-EOF
    #!/usr/bin/env bash
    set -euo pipefail
    systemctl stop apt-daily.timer apt-daily-upgrade.timer unattended-upgrades || true
    cat <<'LIMITS' > /etc/security/limits.d/99-wow-bench.conf
    * soft nofile 65536
    * hard nofile 65536
    LIMITS
    mkdir -p /usr/lib/jvm /opt/wow-bench
    chmod 0777 /opt/wow-bench
    if [ ! -x /usr/lib/jvm/temurin-25/bin/java ]; then
      curl -fsSL "https://api.adoptium.net/v3/binary/latest/25/ga/linux/x64/jdk/hotspot/normal/eclipse" \
        | tar -xz -C /usr/lib/jvm
      dir="$(find /usr/lib/jvm -maxdepth 1 -type d -name 'jdk-25*' | head -n 1)"
      ln -sfn "$dir" /usr/lib/jvm/temurin-25
    fi
    touch /opt/wow-bench/.ready
  EOF

  # Startup script for Local NVMe SSD data nodes (PostgreSQL / MongoDB / Kafka):
  # formats and mounts the PCIe Gen4 Local NVMe SSD as Docker data-root (100k+ IOPS, <0.1ms fsync).
  nvme_startup_script = <<-EOF
    #!/usr/bin/env bash
    set -euo pipefail
    systemctl stop apt-daily.timer apt-daily-upgrade.timer unattended-upgrades || true
    mkdir -p /opt/wow-bench
    chmod 0777 /opt/wow-bench
    NVME_DEV="/dev/disk/by-id/google-local-nvme-ssd-0"
    if [ ! -b "$NVME_DEV" ]; then
      NVME_DEV="$(ls /dev/disk/by-id/google-local-nvme-ssd-* 2>/dev/null | head -n 1 || true)"
    fi
    if [ -n "$NVME_DEV" ] && [ -b "$NVME_DEV" ]; then
      systemctl stop docker || true
      mkfs.ext4 -F -m 0 -E lazy_itable_init=0,lazy_journal_init=0,discard "$NVME_DEV"
      mkdir -p /mnt/disks/nvme0
      mount -o discard,defaults,noatime "$NVME_DEV" /mnt/disks/nvme0
      mkdir -p /mnt/disks/nvme0/docker /mnt/disks/nvme0/data
      chmod 0777 /mnt/disks/nvme0/data
    fi
    cat <<'DOCKERCFG' > /etc/docker/daemon.json
    {
      "data-root": "/mnt/disks/nvme0/docker",
      "log-driver": "json-file",
      "log-opts": { "max-size": "10m", "max-file": "3" },
      "default-ulimits": {
        "nofile": { "Name": "nofile", "Hard": 65536, "Soft": 65536 }
      },
      "features": { "buildkit": true }
    }
    DOCKERCFG
    systemctl restart docker
    touch /opt/wow-bench/.ready
  EOF
}

# Colocate all benchmark cluster VMs on nearby physical hosts for <0.2ms VPC RTT.
resource "google_compute_resource_policy" "compact" {
  name   = "${var.cluster_name}-compact-${var.zone}"
  region = var.region

  group_placement_policy {
    collocation = "COLLOCATED"
  }
}

# Internal-only firewall: benchmark app, store, bus, and load VMs talk exclusively to each other.
# Zero 0.0.0.0/0 public ports are ever exposed.
resource "google_compute_firewall" "bench_internal" {
  name    = "${var.cluster_name}-internal"
  network = data.google_compute_network.ci.name

  allow {
    protocol = "tcp"
    ports    = ["18080", "19090", "5432", "27017", "9092"]
  }

  allow {
    protocol = "icmp"
  }

  source_tags = [local.cluster_tag]
  target_tags = [local.cluster_tag]
}

# Admin & orchestrator SSH strictly via Google Identity-Aware Proxy (IAP).
resource "google_compute_firewall" "bench_iap_ssh" {
  name    = "${var.cluster_name}-iap-ssh"
  network = data.google_compute_network.ci.name

  allow {
    protocol = "tcp"
    ports    = ["22"]
  }

  source_ranges = ["35.235.240.0/20"]
  target_tags   = [local.cluster_tag]
}

resource "google_compute_instance" "load" {
  name         = "${var.cluster_name}-load"
  machine_type = var.load_machine_type
  zone         = var.zone
  tags         = [local.cluster_tag]
  labels       = merge(local.common_labels, { wow-bench-role = "load" })

  resource_policies = [google_compute_resource_policy.compact.self_link]

  boot_disk {
    auto_delete = true
    initialize_params {
      image = "projects/${var.project_id}/global/images/family/${var.runner_image_family}"
      type  = var.boot_disk_type
      size  = 100
    }
  }

  network_interface {
    subnetwork = data.google_compute_subnetwork.ci.self_link
    access_config {
      network_tier = "STANDARD"
    }
  }

  service_account {
    email  = var.runner_sa_email
    scopes = ["cloud-platform"]
  }

  scheduling {
    provisioning_model          = "STANDARD"
    automatic_restart           = false
    on_host_maintenance         = "TERMINATE"
    instance_termination_action = "DELETE"
    max_run_duration {
      seconds = var.max_run_seconds
    }
  }

  metadata = {
    enable-oslogin = "TRUE"
    startup-script = local.jvm_startup_script
  }
}

resource "google_compute_instance" "app" {
  count        = var.app_node_count
  name         = "${var.cluster_name}-app-${count.index + 1}"
  machine_type = var.app_machine_type
  zone         = var.zone
  tags         = [local.cluster_tag]
  labels       = merge(local.common_labels, { wow-bench-role = "app" })

  resource_policies = [google_compute_resource_policy.compact.self_link]

  boot_disk {
    auto_delete = true
    initialize_params {
      image = "projects/${var.project_id}/global/images/family/${var.runner_image_family}"
      type  = var.boot_disk_type
      size  = 100
    }
  }

  network_interface {
    subnetwork = data.google_compute_subnetwork.ci.self_link
    access_config {
      network_tier = "STANDARD"
    }
  }

  service_account {
    email  = var.runner_sa_email
    scopes = ["cloud-platform"]
  }

  scheduling {
    provisioning_model          = "STANDARD"
    automatic_restart           = false
    on_host_maintenance         = "TERMINATE"
    instance_termination_action = "DELETE"
    max_run_duration {
      seconds = var.max_run_seconds
    }
  }

  metadata = {
    enable-oslogin = "TRUE"
    startup-script = local.jvm_startup_script
  }
}

resource "google_compute_instance" "store" {
  name         = "${var.cluster_name}-store"
  machine_type = var.store_machine_type
  zone         = var.zone
  tags         = [local.cluster_tag]
  labels       = merge(local.common_labels, { wow-bench-role = "store" })

  resource_policies = [google_compute_resource_policy.compact.self_link]

  boot_disk {
    auto_delete = true
    initialize_params {
      image = "projects/${var.project_id}/global/images/family/${var.runner_image_family}"
      type  = var.boot_disk_type
      size  = 100
    }
  }

  # c3-*-lssd bundles 2 Local NVMe SSD partitions per 8 vCPU; c3d-*-lssd bundles 1.
  dynamic "scratch_disk" {
    for_each = range(startswith(var.store_machine_type, "c3-") ? 2 : 1)
    content {
      interface = "NVME"
    }
  }

  network_interface {
    subnetwork = data.google_compute_subnetwork.ci.self_link
    access_config {
      network_tier = "STANDARD"
    }
  }

  service_account {
    email  = var.runner_sa_email
    scopes = ["cloud-platform"]
  }

  scheduling {
    provisioning_model          = "STANDARD"
    automatic_restart           = false
    on_host_maintenance         = "TERMINATE"
    instance_termination_action = "DELETE"
    max_run_duration {
      seconds = var.max_run_seconds
    }
  }

  metadata = {
    enable-oslogin = "TRUE"
    startup-script = local.nvme_startup_script
  }
}

resource "google_compute_instance" "bus" {
  count        = var.enable_bus ? 1 : 0
  name         = "${var.cluster_name}-bus"
  machine_type = var.bus_machine_type
  zone         = var.zone
  tags         = [local.cluster_tag]
  labels       = merge(local.common_labels, { wow-bench-role = "bus" })

  resource_policies = [google_compute_resource_policy.compact.self_link]

  boot_disk {
    auto_delete = true
    initialize_params {
      image = "projects/${var.project_id}/global/images/family/${var.runner_image_family}"
      type  = var.boot_disk_type
      size  = 100
    }
  }

  # c3-*-lssd bundles 2 Local NVMe SSD partitions per 8 vCPU; c3d-*-lssd bundles 1.
  dynamic "scratch_disk" {
    for_each = range(startswith(var.bus_machine_type, "c3-") ? 2 : 1)
    content {
      interface = "NVME"
    }
  }

  network_interface {
    subnetwork = data.google_compute_subnetwork.ci.self_link
    access_config {
      network_tier = "STANDARD"
    }
  }

  service_account {
    email  = var.runner_sa_email
    scopes = ["cloud-platform"]
  }

  scheduling {
    provisioning_model          = "STANDARD"
    automatic_restart           = false
    on_host_maintenance         = "TERMINATE"
    instance_termination_action = "DELETE"
    max_run_duration {
      seconds = var.max_run_seconds
    }
  }

  metadata = {
    enable-oslogin = "TRUE"
    startup-script = local.nvme_startup_script
  }
}
