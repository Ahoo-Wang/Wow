/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.gradle

import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property

/**
 * The service's container Dockerfile, `wow { docker { … } }`: what `generateWowDockerfile` writes into
 * `build/wow/docker/Dockerfile` (part of `assemble`), from the service's build and chart metadata.
 *
 * ```kotlin
 * wow {
 *     docker {
 *         baseImage = "eclipse-temurin:25-jre-noble"
 *         httpPort = 8083
 *         internalPort = 9093
 *     }
 * }
 * ```
 *
 * Every property is optional. Unset, [applicationName] follows the Gradle `application` plugin's distribution name
 * (or the project's name), [httpPort] and [internalPort] are derived from `ports.http` and `ports.internal` in
 * `wow { kubernetes { values } }` when named (falling back to the `wow-service` chart's defaults `8080` and `9093`),
 * [baseImage] defaults to JDK 25 (`eclipse-temurin:25-jre-noble`), and [javaOpts] keeps
 * `-XX:+ExitOnOutOfMemoryError`.
 */
abstract class WowDockerExtension {
    /**
     * The base JDK runtime image (`ARG BASE_IMAGE=…`); defaults to `eclipse-temurin:25-jre-noble`. Pin by digest
     * (e.g. `eclipse-temurin:25-jre-noble@sha256:…`) in production for reproducible builds, either here or at image
     * build time (`docker build --build-arg BASE_IMAGE=…`).
     */
    abstract val baseImage: Property<String>

    /**
     * The Gradle distribution and launcher name (`build/install/<applicationName>` and
     * `ENTRYPOINT ["bin/<applicationName>"]`). Defaults to the `application` plugin's distribution base name when
     * applied, else the project's name.
     */
    abstract val applicationName: Property<String>

    /**
     * The public HTTP port declared in `EXPOSE`. Unset, derived from `ports.http` in `wow { kubernetes { values } }`
     * (in file order, last wins), falling back to the `wow-service` chart default (`8080`).
     */
    abstract val httpPort: Property<Int>

    /**
     * The internal cluster/peer port declared in `EXPOSE`. Unset, derived from `ports.internal` in
     * `wow { kubernetes { values } }` (in file order, last wins), falling back to the `wow-service` chart default
     * (`9093`).
     */
    abstract val internalPort: Property<Int>

    /**
     * The container's default `JAVA_OPTS` (`ENV JAVA_OPTS="…"`). Defaults to `-XX:+ExitOnOutOfMemoryError` so an
     * out-of-memory error terminates the process and lets the orchestrator restart it.
     */
    abstract val javaOpts: Property<String>

    /**
     * Shell filename globs (`case` patterns matched against JAR basenames under `lib/`) that stay in the
     * fast-changing application layer instead of the immutable third-party dependency layer.
     *
     * Unset (or empty), derived as `*-SNAPSHOT*.jar`, `<prefix>-*.jar` (from the service and application names with
     * any trailing `-service` or `-server` removed), and `${APP_NAME}-*.jar`. Every other JAR in `lib/` is staged
     * into the dependency layer first with `chmod 0644` and `touch -d '@0'` so its layer digest stays stable across
     * CI runners. When set, replaces the derived defaults with the specified patterns.
     */
    abstract val appJarPatterns: ListProperty<String>

    /** Where `generateWowDockerfile` writes the Dockerfile; `build/wow/docker/Dockerfile` by default. */
    abstract val outputFile: RegularFileProperty
}
