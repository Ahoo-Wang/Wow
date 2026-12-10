/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import org.gradle.api.artifacts.dsl.RepositoryHandler
import org.gradle.api.artifacts.repositories.MavenArtifactRepository

/*
 * CI-only Gradle init script: prepends Google's official read-only Maven Central mirror ahead of Maven Central so
 * GitHub Actions' shared egress IPs do not trip Maven Central's HTTP 429 rate limits, while keeping mavenCentral() as
 * fallback and preserving gradle.properties's retry settings (#8627).
 *
 * Never loaded in local developer builds, and never affects published POMs or Gradle module metadata (which carry no
 * repository URLs). Inserted immediately before Maven Central (never before preceding custom repositories such as
 * publicationConsumerCheck's scratch repository) and skipped on any handler that declares no Maven Central repository
 * (respecting RepositoriesMode.FAIL_ON_PROJECT_REPOS / PREFER_SETTINGS).
 */

val mirrorName = "GoogleMavenCentralMirror"
val mirrorUrl = "https://maven-central.storage-download.googleapis.com/maven2"
val mavenCentralHosts = setOf("repo.maven.apache.org", "repo1.maven.org")
val gradlePluginPortalHosts = setOf("plugins.gradle.org")

fun RepositoryHandler.isMirrorPresent(): Boolean =
    any { it is MavenArtifactRepository && it.url.toString().trimEnd('/') == mirrorUrl }

fun RepositoryHandler.insertMirrorBefore(index: Int) {
    val mirror = maven {
        name = mirrorName
        setUrl(mirrorUrl)
    }
    remove(mirror)
    add(index, mirror)
}

fun RepositoryHandler.prependMirrorBeforeMavenCentral() {
    if (isMirrorPresent()) return
    val centralIndex = indexOfFirst {
        it is MavenArtifactRepository && it.url.host in mavenCentralHosts
    }
    if (centralIndex >= 0) {
        insertMirrorBefore(centralIndex)
    }
}

fun RepositoryHandler.prependMirrorForPluginManagement() {
    if (isMirrorPresent()) return
    if (isEmpty()) {
        // Gradle adds gradlePluginPortal() implicitly only when pluginManagement.repositories is empty;
        // keep it (and mavenCentral()) as fallback behind the mirror.
        maven {
            name = mirrorName
            setUrl(mirrorUrl)
        }
        gradlePluginPortal()
        mavenCentral()
        return
    }
    val targetIndex = indexOfFirst {
        it is MavenArtifactRepository &&
            (it.url.host in mavenCentralHosts || it.url.host in gradlePluginPortalHosts)
    }
    if (targetIndex >= 0) {
        insertMirrorBefore(targetIndex)
    }
}

gradle.settingsEvaluated {
    pluginManagement.repositories.prependMirrorForPluginManagement()
    dependencyResolutionManagement.repositories.prependMirrorBeforeMavenCentral()
}

gradle.beforeProject {
    buildscript.repositories.prependMirrorBeforeMavenCentral()
    repositories.prependMirrorBeforeMavenCentral()
}

gradle.afterProject {
    buildscript.repositories.prependMirrorBeforeMavenCentral()
    repositories.prependMirrorBeforeMavenCentral()
}
