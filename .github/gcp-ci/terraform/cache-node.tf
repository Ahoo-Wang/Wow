# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.

# Persistent data disk for the Gradle Build Cache Node storage.
resource "google_compute_disk" "cache_data" {
  name       = "wow-ci-cache-data"
  type       = "pd-balanced"
  zone       = var.zone
  size       = var.cache_disk_size_gb
  depends_on = [google_project_service.apis]
}

resource "google_service_account" "cache_node" {
  account_id   = "wow-ci-cache-sa"
  display_name = "Wow CI Gradle Build Cache Node"
  depends_on   = [google_project_service.apis]
}

resource "google_project_iam_member" "cache_node_logging" {
  project = var.project_id
  role    = "roles/logging.logWriter"
  member  = "serviceAccount:${google_service_account.cache_node.email}"
}

locals {
  # Pinned container image digests (held by workflow-images.test.mjs and Renovate).
  # renovate: datasource=docker
  gradle_cache_node_image = "gradle/build-cache-node:21.2.2@sha256:183797af34f875472aa51e7c50042fc3422fe1e228e1b2ceecde456343c32dfa"
  # renovate: datasource=docker
  caddy_image             = "caddy:2.9.1-alpine@sha256:b4e3952384eb9524a887633ce65c752dd7c71314d2c2acf98cd5c715aaa534f0"
  cache_max_size_mb       = max(var.cache_disk_size_gb - 10, 10) * 1000
}

resource "google_compute_instance" "cache_node" {
  name                      = "wow-ci-cache"
  machine_type              = var.cache_machine_type
  zone                      = var.zone
  tags                      = ["wow-ci-cache"]
  allow_stopping_for_update = true

  boot_disk {
    initialize_params {
      image = "ubuntu-os-cloud/ubuntu-2404-lts-amd64"
      size  = 20
      type  = "pd-balanced"
    }
  }

  attached_disk {
    source      = google_compute_disk.cache_data.self_link
    device_name = "cache-data"
  }

  network_interface {
    subnetwork = google_compute_subnetwork.ci.self_link
    network_ip = google_compute_address.cache_internal.address
    access_config {
      nat_ip       = google_compute_address.cache_external.address
      network_tier = "STANDARD"
    }
  }

  service_account {
    email  = google_service_account.cache_node.email
    scopes = ["https://www.googleapis.com/auth/logging.write"]
  }

  metadata = {
    enable-oslogin = "TRUE"
    startup-script = <<-EOF
      #!/usr/bin/env bash
      set -euo pipefail

      # Format & mount persistent cache disk once.
      DISK="/dev/disk/by-id/google-cache-data"
      MOUNT_DIR="/var/lib/gradle-build-cache"
      mkdir -p "$MOUNT_DIR"
      if ! blkid "$DISK" >/dev/null 2>&1; then
        mkfs.ext4 -m 0 -E lazy_itable_init=0,lazy_journal_init=0,discard "$DISK"
      fi
      if ! mountpoint -q "$MOUNT_DIR"; then
        mount -o discard,defaults "$DISK" "$MOUNT_DIR"
      fi
      grep -q "$MOUNT_DIR" /etc/fstab || echo "$DISK $MOUNT_DIR ext4 discard,defaults,nofail 0 2" >> /etc/fstab
      mkdir -p "$MOUNT_DIR/conf"

      # Standalone Gradle Build Cache Node config: loopback-only listener,
      # Caddy enforces read-only (:8080) vs writer (:8081) and optional HTTPS (:443).
      cat <<'NODE_CFG' > "$MOUNT_DIR/conf/config.yaml"
      version: 5
      cache:
        targetSize:
          type: fixed
          size: ${local.cache_max_size_mb}
        accessControl:
          anonymousLevel: readwrite
      NODE_CFG
      chown -R 1000:1000 "$MOUNT_DIR"

      # Install Docker if absent.
      if ! command -v docker >/dev/null 2>&1; then
        apt-get update -qq
        apt-get install -y -qq docker.io
        systemctl enable --now docker
      fi

      mkdir -p /etc/wow-cache
      cat <<'CADDY' > /etc/wow-cache/Caddyfile
      {
        admin off
      }

      # Port 8080 (VPC internal): strictly READ-ONLY (GET/HEAD on /cache/*) for all CI runners.
      :8080 {
        @allowed {
          method GET HEAD
          path /cache/*
        }
        handle @allowed {
          reverse_proxy 127.0.0.1:5071
        }
        handle {
          respond 403
        }
      }

      # Port 8081 (VPC internal): READ+WRITE (/cache/*), firewalled to tag `wow-ci-cache-writer` only.
      :8081 {
        @cache path /cache/*
        handle @cache {
          reverse_proxy 127.0.0.1:5071
        }
        handle {
          respond 403
        }
      }
      CADDY

      if [ -n "${var.cache_domain}" ] && [ "${var.enable_public_cache_https}" = "true" ]; then
        cat <<'PUBLIC_CADDY' >> /etc/wow-cache/Caddyfile

      ${var.cache_domain} {
        @read {
          method GET HEAD
          path /cache/*
        }
        handle @read {
          reverse_proxy 127.0.0.1:5071
        }
        @write {
          method PUT
          path /cache/*
        }
        handle @write {
      PUBLIC_CADDY
        if [ -n "${var.cache_basic_auth_bcrypt}" ]; then
          cat <<'AUTH_CADDY' >> /etc/wow-cache/Caddyfile
          basic_auth {
            ${var.cache_basic_auth_user} ${var.cache_basic_auth_bcrypt}
          }
          reverse_proxy 127.0.0.1:5071
      AUTH_CADDY
        else
          echo "          respond 403" >> /etc/wow-cache/Caddyfile
        fi
        cat <<'END_CADDY' >> /etc/wow-cache/Caddyfile
        }
        handle {
          respond 403
        }
      }
      END_CADDY
      fi

      docker rm -f gradle-build-cache-node wow-cache-proxy >/dev/null 2>&1 || true

      # Bind Gradle Build Cache Node strictly to loopback so only Caddy exposes it.
      docker run -d --name gradle-build-cache-node --restart unless-stopped \
        -p 127.0.0.1:5071:5071 \
        -v "$MOUNT_DIR:/data" \
        "${local.gradle_cache_node_image}" \
        start --data-dir=/data

      docker run -d --name wow-cache-proxy --restart unless-stopped \
        --network host \
        -v /etc/wow-cache/Caddyfile:/etc/caddy/Caddyfile:ro \
        -v /var/lib/caddy:/data \
        "${local.caddy_image}"
    EOF
  }

  depends_on = [google_project_service.apis]
}
