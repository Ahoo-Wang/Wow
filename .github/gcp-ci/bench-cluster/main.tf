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
  # The JDK the load and app VMs run, checked against its SHA-256 (the release's `.sha256.txt`): kept equal to
  # golden-image/build-image.sh's TEMURIN25_VERSION and TEMURIN25_SHA256, which gcp-ci-inputs.test.mjs holds.
  # renovate: datasource=github-release-attachments depName=adoptium/temurin25-binaries versioning=regex:^jdk-(?<major>\d+)\.(?<minor>\d+)\.(?<patch>\d+)(?:\.(?<build>\d+))?\+\d+$
  temurin25_version = "jdk-25.0.5.1+2"
  temurin25_sha256  = "760f91b22c3efc9bd1b64ff950598231be82928cc807e30691a0e7a2995a62c0"
  temurin25_archive = "OpenJDK25U-jdk_x64_linux_hotspot_${replace(trimprefix(local.temurin25_version, "jdk-"), "+", "_")}.tar.gz"

  cluster_tag              = "${var.cluster_name}-cluster"
  effective_bus_node_count = var.enable_bus ? var.bus_node_count : 0

  common_labels = {
    wow-bench-cluster = var.cluster_name
    wow-bench-phase   = var.bench_phase
    managed-by        = "terraform"
  }

  # Explicit Local NVMe SSD partition count map by GCE machine type:
  # - 0 for non-'-lssd' machines (e.g. Hyperdisk Balanced calibration VMs)
  # - 2 for c3-standard-8-lssd (2x375 GiB = 750 GiB)
  # - 4 for c3-standard-22-lssd (4x375 GiB = 1.5 TiB)
  # - 8 for c3-standard-44-lssd (8x375 GiB = 3.0 TiB)
  # - 1 for c3d-*-lssd (1x375 GiB)
  lssd_disk_counts = {
    "c3-standard-8-lssd"   = 2
    "c3-standard-22-lssd"  = 4
    "c3-standard-44-lssd"  = 8
    "c3d-standard-8-lssd"  = 1
    "c3d-standard-16-lssd" = 1
    "c3d-standard-30-lssd" = 1
  }

  store_lssd_count = var.store_disk_mode == "lssd" ? lookup(
    local.lssd_disk_counts,
    var.store_machine_type,
    endswith(var.store_machine_type, "-lssd") ? 1 : 0,
  ) : 0

  bus_lssd_count = lookup(
    local.lssd_disk_counts,
    var.bus_machine_type,
    endswith(var.bus_machine_type, "-lssd") ? 1 : 0,
  )

  aux_lssd_count = lookup(
    local.lssd_disk_counts,
    var.aux_machine_type,
    endswith(var.aux_machine_type, "-lssd") ? 1 : 0,
  )

  # Common host setup shared by all benchmark VMs:
  # - Quiesce unattended background apt updates
  # - Tune Linux TCP ephemeral ports, socket backlog, and file-descriptor ulimits (nofile=131072)
  # - Provision local user 'wowbench' with passwordless sudo and ephemeral VPC SSH public key
  #   (keeps OS Login + IAP SSH intact for operators while allowing <0.2ms VPC ControlMaster SSH)
  common_host_init = <<-EOF
    systemctl stop apt-daily.timer apt-daily-upgrade.timer unattended-upgrades || true
    cat <<'LIMITS' > /etc/security/limits.d/99-wow-bench.conf
    * soft nofile 131072
    * hard nofile 131072
    root soft nofile 131072
    root hard nofile 131072
    LIMITS
    cat <<'SYSCTL' > /etc/sysctl.d/99-wow-bench.conf
    net.ipv4.ip_local_port_range = 10000 65535
    net.ipv4.tcp_tw_reuse = 1
    net.core.somaxconn = 65535
    SYSCTL
    sysctl --system >/dev/null 2>&1 || sysctl -p /etc/sysctl.d/99-wow-bench.conf || true
    if ! id -u wowbench >/dev/null 2>&1; then
      useradd -m -s /bin/bash wowbench
    fi
    if getent group docker >/dev/null 2>&1; then
      usermod -aG docker wowbench || true
    fi
    cat <<'SUDOERS' > /etc/sudoers.d/99-wowbench
    wowbench ALL=(ALL) NOPASSWD:ALL
    SUDOERS
    chmod 0440 /etc/sudoers.d/99-wowbench
    mkdir -p /home/wowbench/.ssh
    chmod 0700 /home/wowbench/.ssh
    %{if trimspace(var.intra_ssh_public_key) != ""}
    cat <<'PUBKEY' > /home/wowbench/.ssh/authorized_keys
    ${trimspace(var.intra_ssh_public_key)}
    PUBKEY
    chmod 0600 /home/wowbench/.ssh/authorized_keys
    %{endif}
    chown -R wowbench:wowbench /home/wowbench/.ssh
    mkdir -p /etc/ssh/sshd_config.d
    cat <<'SSHD' > /etc/ssh/sshd_config.d/99-wowbench.conf
    Match User wowbench
        PubkeyAuthentication yes
        AuthorizedKeysFile .ssh/authorized_keys
        AuthorizedKeysCommand none
    SSHD
    systemctl reload ssh >/dev/null 2>&1 || systemctl reload sshd >/dev/null 2>&1 || true
    mkdir -p /opt/wow-bench
    chmod 0777 /opt/wow-bench
  EOF

  # Startup script for JVM nodes (load generator & app servers): installs Temurin JDK 25
  # into /usr/lib/jvm/temurin-25 and prepares jq/ping utilities for VPC telemetry.
  jvm_startup_script = <<-EOF
    #!/usr/bin/env bash
    set -euo pipefail
    ${local.common_host_init}
    if ! command -v jq >/dev/null 2>&1 || ! command -v ping >/dev/null 2>&1; then
      DEBIAN_FRONTEND=noninteractive apt-get update -qq
      DEBIAN_FRONTEND=noninteractive apt-get install -y -qq jq iputils-ping
    fi
    mkdir -p /usr/lib/jvm
    if [ ! -x /usr/lib/jvm/temurin-25/bin/java ]; then
      curl -fsSLo "/tmp/${local.temurin25_archive}" \
        "https://github.com/adoptium/temurin25-binaries/releases/download/${replace(local.temurin25_version, "+", "%2B")}/${local.temurin25_archive}"
      echo "${local.temurin25_sha256}  /tmp/${local.temurin25_archive}" | sha256sum --check --strict
      tar -xzf "/tmp/${local.temurin25_archive}" -C /usr/lib/jvm
      rm -f "/tmp/${local.temurin25_archive}"
      ln -sfn "/usr/lib/jvm/${local.temurin25_version}" /usr/lib/jvm/temurin-25
    fi
    /usr/lib/jvm/temurin-25/bin/java -version
    touch /opt/wow-bench/.ready
  EOF

  # Startup script for Local NVMe SSD data nodes (PostgreSQL / MongoDB / Kafka / Aux):
  # detects all attached Local NVMe SSDs; builds RAID-0 (/dev/md0) with ext4 when >=2 disks
  # are attached (e.g. 2x on c3-standard-8-lssd, 4x on c3-standard-22-lssd), or formats and
  # mounts the single disk directly, and sets Docker data-root to /mnt/disks/nvme0/docker.
  nvme_startup_script = <<-EOF
    #!/usr/bin/env bash
    set -euo pipefail
    ${local.common_host_init}
    NVME_DEVS=()
    for dev in /dev/disk/by-id/google-local-nvme-ssd-*; do
      if [ -b "$dev" ]; then
        NVME_DEVS+=("$dev")
      fi
    done
    if [ "$${#NVME_DEVS[@]}" -ge 2 ]; then
      if ! command -v mdadm >/dev/null 2>&1; then
        DEBIAN_FRONTEND=noninteractive apt-get update -qq
        DEBIAN_FRONTEND=noninteractive apt-get install -y -qq mdadm
      fi
      systemctl stop docker || true
      if ! mountpoint -q /mnt/disks/nvme0; then
        if [ ! -b /dev/md0 ]; then
          mdadm --create --verbose /dev/md0 --level=0 --raid-devices="$${#NVME_DEVS[@]}" --force --run "$${NVME_DEVS[@]}"
        fi
        mkfs.ext4 -F -m 0 -E lazy_itable_init=0,lazy_journal_init=0,discard /dev/md0
        mkdir -p /mnt/disks/nvme0
        mount -o discard,defaults,noatime /dev/md0 /mnt/disks/nvme0
      fi
    elif [ "$${#NVME_DEVS[@]}" -eq 1 ]; then
      systemctl stop docker || true
      if ! mountpoint -q /mnt/disks/nvme0; then
        mkfs.ext4 -F -m 0 -E lazy_itable_init=0,lazy_journal_init=0,discard "$${NVME_DEVS[0]}"
        mkdir -p /mnt/disks/nvme0
        mount -o discard,defaults,noatime "$${NVME_DEVS[0]}" /mnt/disks/nvme0
      fi
    fi
    mkdir -p /mnt/disks/nvme0/docker /mnt/disks/nvme0/data
    chmod 0777 /mnt/disks/nvme0/data
    cat <<'DOCKERCFG' > /etc/docker/daemon.json
    {
      "data-root": "/mnt/disks/nvme0/docker",
      "log-driver": "json-file",
      "log-opts": { "max-size": "10m", "max-file": "3" },
      "default-ulimits": {
        "nofile": { "Name": "nofile", "Hard": 131072, "Soft": 131072 }
      },
      "features": { "buildkit": true }
    }
    DOCKERCFG
    systemctl restart docker
    touch /opt/wow-bench/.ready
  EOF

  # Startup script for Hyperdisk Balanced store calibration VMs:
  # formats and mounts the attached hyperdisk-balanced volume (/dev/disk/by-id/google-store-data)
  # at /mnt/disks/nvme0 so Docker data-root (/mnt/disks/nvme0/docker) matches the LSSD layout.
  hyperdisk_startup_script = <<-EOF
    #!/usr/bin/env bash
    set -euo pipefail
    ${local.common_host_init}
    HD_DEV="/dev/disk/by-id/google-store-data"
    for _ in $(seq 1 30); do
      [ -b "$HD_DEV" ] && break
      sleep 1
    done
    if [ ! -b "$HD_DEV" ]; then
      echo "Attached Hyperdisk device $HD_DEV not found" >&2
      exit 1
    fi
    systemctl stop docker || true
    if ! mountpoint -q /mnt/disks/nvme0; then
      if ! blkid "$HD_DEV" >/dev/null 2>&1; then
        mkfs.ext4 -F -m 0 -E lazy_itable_init=0,lazy_journal_init=0,discard "$HD_DEV"
      fi
      mkdir -p /mnt/disks/nvme0
      mount -o discard,defaults,noatime "$HD_DEV" /mnt/disks/nvme0
    fi
    mkdir -p /mnt/disks/nvme0/docker /mnt/disks/nvme0/data
    chmod 0777 /mnt/disks/nvme0/data
    cat <<'DOCKERCFG' > /etc/docker/daemon.json
    {
      "data-root": "/mnt/disks/nvme0/docker",
      "log-driver": "json-file",
      "log-opts": { "max-size": "10m", "max-file": "3" },
      "default-ulimits": {
        "nofile": { "Name": "nofile", "Hard": 131072, "Soft": 131072 }
      },
      "features": { "buildkit": true }
    }
    DOCKERCFG
    systemctl restart docker
    touch /opt/wow-bench/.ready
  EOF
}

# Colocate all benchmark cluster VMs in var.zone on nearby physical hosts for <0.2ms VPC RTT.
resource "google_compute_resource_policy" "compact" {
  name   = "${var.cluster_name}-compact-${var.zone}"
  region = var.region

  group_placement_policy {
    collocation = "COLLOCATED"
  }
}

# Internal-only firewall: benchmark load, app, store, bus, and aux VMs talk exclusively to each other.
# Zero 0.0.0.0/0 public ports are ever exposed.
resource "google_compute_firewall" "bench_internal" {
  name    = "${var.cluster_name}-internal"
  network = data.google_compute_network.ci.name

  allow {
    protocol = "tcp"
    ports    = ["22", "18080", "19090", "19999", "5432", "27017", "27018", "27019", "9092", "9093", "29093", "8123", "9200"]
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

# Attached Hyperdisk Balanced volumes for store calibration mode (store_disk_mode = "hyperdisk").
# Managed by Terraform (deleted on `terraform destroy`). Once the whole apply has succeeded, cluster-bench.sh sets
# GCE `set-disk-auto-delete --auto-delete`, and max_run_duration deletes them too; before that, only a destroy does.
resource "google_compute_disk" "store_data" {
  count                  = var.store_disk_mode == "hyperdisk" ? var.store_node_count : 0
  name                   = "${var.cluster_name}-store-${count.index + 1}-data"
  type                   = "hyperdisk-balanced"
  zone                   = var.zone
  size                   = var.store_hyperdisk_size_gb
  provisioned_iops       = var.store_hyperdisk_iops
  provisioned_throughput = var.store_hyperdisk_throughput_mb
  labels                 = merge(local.common_labels, { wow-bench-role = "store-data" })

  lifecycle {
    create_before_destroy = false
  }
}

resource "google_compute_instance" "store" {
  count        = var.store_node_count
  name         = "${var.cluster_name}-store-${count.index + 1}"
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

  dynamic "scratch_disk" {
    for_each = range(local.store_lssd_count)
    content {
      interface = "NVME"
    }
  }

  dynamic "attached_disk" {
    for_each = var.store_disk_mode == "hyperdisk" ? [google_compute_disk.store_data[count.index].self_link] : []
    content {
      source      = attached_disk.value
      device_name = "store-data"
      mode        = "READ_WRITE"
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
    startup-script = var.store_disk_mode == "hyperdisk" ? local.hyperdisk_startup_script : local.nvme_startup_script
  }
}

resource "google_compute_instance" "bus" {
  count        = local.effective_bus_node_count
  name         = "${var.cluster_name}-bus-${count.index + 1}"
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

  dynamic "scratch_disk" {
    for_each = range(local.bus_lssd_count)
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

resource "google_compute_instance" "aux" {
  count        = var.enable_aux ? 1 : 0
  name         = "${var.cluster_name}-aux"
  machine_type = var.aux_machine_type
  zone         = var.zone
  tags         = [local.cluster_tag]
  labels       = merge(local.common_labels, { wow-bench-role = "aux" })

  resource_policies = [google_compute_resource_policy.compact.self_link]

  boot_disk {
    auto_delete = true
    initialize_params {
      image = "projects/${var.project_id}/global/images/family/${var.runner_image_family}"
      type  = var.boot_disk_type
      size  = 100
    }
  }

  dynamic "scratch_disk" {
    for_each = range(local.aux_lssd_count)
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
