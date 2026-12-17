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

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.security.MessageDigest

/**
 * Writes the service's multi-stage non-root JVM Dockerfile into [outputFile], derived from the service name written
 * by [GenerateHelmValues] ([generatedValues]), the Gradle distribution name ([applicationName]), the `ports` block of
 * `wow { kubernetes { values } }` ([kubernetesValues]), and any explicit overrides in `wow { docker { … } }`.
 */
@CacheableTask
internal abstract class GenerateDockerfile : DefaultTask() {
    /** The values the build knows: `generateWowHelmValues`'s file, which names the service. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val generatedValues: RegularFileProperty

    /** Optional deployment values files (`wow { kubernetes { values } }`), read in order for `ports.http`/`internal`. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val kubernetesValues: ConfigurableFileCollection

    /**
     * The order of [kubernetesValues], which decides which file's `ports` wins: the SHA-256 of each file's contents,
     * in order, matching [GenerateKubernetes.valuesOrder].
     */
    @get:Input
    val valuesOrder: Provider<List<String>>
        get() = kubernetesValues.elements.map { files -> files.map { sha256(existing(it.asFile)) } }

    /** The Gradle distribution and launcher name (`build/install/<app>` and `bin/<app>`). */
    @get:Input
    abstract val applicationName: Property<String>

    /** The default base JDK image (`ARG BASE_IMAGE=…`). */
    @get:Input
    abstract val baseImage: Property<String>

    /** Optional explicit public HTTP port override (`wow { docker { httpPort } }`). */
    @get:Input
    @get:Optional
    abstract val httpPort: Property<Int>

    /** Optional explicit internal port override (`wow { docker { internalPort } }`). */
    @get:Input
    @get:Optional
    abstract val internalPort: Property<Int>

    /** The default container `JAVA_OPTS` (`ENV JAVA_OPTS="…"`). */
    @get:Input
    abstract val javaOpts: Property<String>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val service = GenerateKubernetes.serviceOf(generatedValues.get().asFile)
        val app = validateApplicationName(applicationName.get())
        val image = validateBaseImage(baseImage.get())
        val opts = validateJavaOpts(javaOpts.get())
        val chartPorts = portsOf(kubernetesValues.files.map(::existing))
        val publicPort = validatePort(
            "httpPort",
            httpPort.orNull ?: chartPorts.http ?: DEFAULT_HTTP_PORT,
        )
        val clusterPort = validatePort(
            "internalPort",
            internalPort.orNull ?: chartPorts.internal ?: DEFAULT_INTERNAL_PORT,
        )
        if (publicPort == clusterPort) {
            throw GradleException(
                "$name: httpPort and internalPort must differ (both are $publicPort): set distinct ports in " +
                    "wow { docker { httpPort = …; internalPort = … } } or in your Helm values files.",
            )
        }
        val target = outputFile.get().asFile
        target.parentFile.mkdirs()
        target.writeText(
            render(
                service = service,
                applicationName = app,
                baseImage = image,
                httpPort = publicPort,
                internalPort = clusterPort,
                javaOpts = opts,
            ),
        )
    }

    /** Ports extracted from one or more Helm values YAML files. */
    internal data class ChartPorts(val http: Int? = null, val internal: Int? = null)

    companion object {
        const val DEFAULT_BASE_IMAGE = "eclipse-temurin:25-jre-noble"
        const val DEFAULT_HTTP_PORT = 8080
        const val DEFAULT_INTERNAL_PORT = 9093
        const val DEFAULT_JAVA_OPTS = "-XX:+ExitOnOutOfMemoryError"
        private const val MIN_PORT = 1
        private const val MAX_PORT = 65_535
        private val APPLICATION_NAME_PATTERN = Regex("""[A-Za-z0-9._-]+""")
        private val TOP_LEVEL_KEY = Regex("""^[^\s#][^:]*:.*$""")
        private val PORTS_SECTION = Regex("""^ports\s*:\s*(?:#.*)?$""")
        private val PORT_ENTRY = Regex("""^(\s+)(http|internal)\s*:\s*([^#\r\n]*?)\s*(?:#.*)?$""")

        internal fun render(
            service: String,
            applicationName: String,
            baseImage: String,
            httpPort: Int,
            internalPort: Int,
            javaOpts: String,
        ): String = buildString {
            appendLine("# Generated by the Wow Gradle plugin (${WowPlugin.DOCKERFILE_TASK}) for $service.")
            appendLine("# Build from the service module directory after `./gradlew installDist`:")
            appendLine("#   docker build -f build/wow/docker/Dockerfile -t $service:local .")
            appendLine(
                "# JDK 25, as Wow recommends to run on; override with `--build-arg BASE_IMAGE=...` or " +
                    "`wow { docker { baseImage = \"...\" } }`.",
            )
            appendLine("ARG BASE_IMAGE=$baseImage")
            appendLine("ARG APP_NAME=$applicationName")
            appendLine("ARG WORK_HOME=/opt/\${APP_NAME}")
            appendLine()
            appendLine("FROM \${BASE_IMAGE} AS base")
            appendLine()
            appendLine("FROM base AS build")
            appendLine("ARG WORK_HOME")
            appendLine("ARG APP_NAME")
            appendLine()
            appendLine("WORKDIR \${WORK_HOME}")
            appendLine("COPY build/install/\${APP_NAME} .")
            appendLine()
            appendLine("FROM base AS run")
            appendLine("ARG WORK_HOME")
            appendLine()
            appendLine("# A numeric user, so the pod's runAsNonRoot can verify it.")
            appendLine("RUN groupadd -r -g 10001 appgroup && useradd -r -u 10001 -g appgroup appuser")
            appendLine()
            appendLine("COPY --from=build --chown=10001:10001 \${WORK_HOME} \${WORK_HOME}")
            appendLine()
            appendLine("WORKDIR \${WORK_HOME}")
            appendLine("EXPOSE $httpPort $internalPort")
            if (javaOpts.isNotBlank()) {
                appendLine()
                appendLine(
                    "# An OutOfMemoryError ends the process, so its orchestrator starts it again and the other nodes " +
                        "take its partitions",
                )
                appendLine("# over; a JAVA_OPTS of your own replaces this (the wow-service chart's javaOpts keeps it).")
                appendLine("ENV JAVA_OPTS=\"$javaOpts\"")
            }
            appendLine()
            appendLine("USER 10001")
            appendLine("STOPSIGNAL SIGTERM")
            appendLine()
            appendLine("ENTRYPOINT [\"bin/$applicationName\"]")
        }

        /**
         * Reads top-level `ports.http` and `ports.internal` from [files] in order (last file wins, matching Helm `-f`).
         */
        internal fun portsOf(files: List<File>): ChartPorts {
            var http: Int? = null
            var internal: Int? = null
            files.forEach { file ->
                val parsed = parsePorts(file.readText(), file.path)
                if (parsed.http != null) http = parsed.http
                if (parsed.internal != null) internal = parsed.internal
            }
            return ChartPorts(http, internal)
        }

        internal fun parsePorts(yaml: String, source: String): ChartPorts {
            val block = portsBlockLines(yaml)
            val sectionIndent = block.firstOrNull()?.takeWhile(Char::isWhitespace)?.length ?: return ChartPorts()
            var http: Int? = null
            var internal: Int? = null
            block.forEach { line ->
                val match = PORT_ENTRY.matchEntire(line) ?: return@forEach
                if (match.groupValues[1].length != sectionIndent) return@forEach
                val key = match.groupValues[2]
                val parsed = parsePortValue(key, match.groupValues[3], source)
                if (key == "http") http = parsed else internal = parsed
            }
            return ChartPorts(http, internal)
        }

        private fun portsBlockLines(yaml: String): List<String> {
            val lines = mutableListOf<String>()
            var inPorts = false
            for (line in yaml.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                if (!inPorts) {
                    inPorts = PORTS_SECTION.matches(line)
                } else if (TOP_LEVEL_KEY.matches(line)) {
                    inPorts = false
                } else {
                    lines += line
                }
            }
            return lines
        }

        private fun parsePortValue(key: String, rawValue: String, source: String): Int {
            val raw = rawValue.trim().removeSurrounding("\"").removeSurrounding("'")
            return raw.toIntOrNull() ?: throw GradleException(
                "Invalid ports.$key value \"$raw\" in \"$source\": expected an integer port ($MIN_PORT..$MAX_PORT).",
            )
        }

        private fun validateApplicationName(name: String): String {
            if (!APPLICATION_NAME_PATTERN.matches(name)) {
                throw GradleException(
                    "wow { docker { applicationName } } must match [A-Za-z0-9._-]+, was \"$name\".",
                )
            }
            return name
        }

        private fun validateBaseImage(image: String): String {
            if (image.isBlank() || image.any(Char::isWhitespace)) {
                throw GradleException(
                    "wow { docker { baseImage } } must be a non-blank image reference without whitespace, was \"$image\".",
                )
            }
            return image
        }

        private fun validateJavaOpts(opts: String): String {
            if ('\n' in opts || '\r' in opts || '"' in opts) {
                throw GradleException(
                    "wow { docker { javaOpts } } must not contain newlines or double quotes.",
                )
            }
            return opts.trim()
        }

        private fun validatePort(name: String, port: Int): Int {
            if (port !in MIN_PORT..MAX_PORT) {
                throw GradleException(
                    "wow { docker { $name } } must be in $MIN_PORT..$MAX_PORT, was $port.",
                )
            }
            return port
        }

        private fun existing(file: File): File = file.takeIf { it.isFile } ?: throw GradleException(
            "wow { kubernetes { values.from(…) } } names \"${file.path}\", which does not exist: correct the path in " +
                "values.from(…), or remove it.",
        )

        private fun sha256(file: File): String = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
    }
}
