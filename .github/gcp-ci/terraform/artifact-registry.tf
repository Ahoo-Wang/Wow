# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.

# Repository for the Cloud Run dispatcher image.
resource "google_artifact_registry_repository" "ci_tools" {
  location      = var.region
  repository_id = "wow-ci-tools"
  description   = "Container images for the Wow GCP CI runner dispatcher."
  format        = "DOCKER"
  depends_on    = [google_project_service.apis]
}

# Pull-through remote repository for Docker Hub (eliminates Docker Hub 429s and provides $0 same-region pulls).
resource "google_artifact_registry_repository" "dockerhub_mirror" {
  location      = var.region
  repository_id = "dockerhub-mirror"
  description   = "Pull-through cache for Docker Hub images used by Testcontainers and CI."
  format        = "DOCKER"
  mode          = "REMOTE_REPOSITORY"

  remote_repository_config {
    description = "Docker Hub remote repository"
    docker_repository {
      public_repository = "DOCKER_HUB"
    }
  }

  cleanup_policies {
    id     = "delete-stale-cached-images"
    action = "DELETE"
    condition {
      older_than = "2592000s" # 30 days
    }
  }

  depends_on = [google_project_service.apis]
}

# Pull-through remote repository for GHCR (e.g. CoSec Gateway and Wow service images).
resource "google_artifact_registry_repository" "ghcr_mirror" {
  location      = var.region
  repository_id = "ghcr-mirror"
  description   = "Pull-through cache for ghcr.io images."
  format        = "DOCKER"
  mode          = "REMOTE_REPOSITORY"

  remote_repository_config {
    description = "GitHub Container Registry remote repository"
    docker_repository {
      custom_repository {
        uri = "https://ghcr.io"
      }
    }
  }

  cleanup_policies {
    id     = "delete-stale-ghcr-images"
    action = "DELETE"
    condition {
      older_than = "2592000s" # 30 days
    }
  }

  depends_on = [google_project_service.apis]
}
