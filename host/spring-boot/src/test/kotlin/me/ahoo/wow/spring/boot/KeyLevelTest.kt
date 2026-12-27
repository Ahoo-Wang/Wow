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

package me.ahoo.wow.spring.boot

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.env.PropertiesPropertySourceLoader
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.core.env.PropertySource
import org.springframework.core.io.ByteArrayResource
import org.springframework.core.io.FileSystemResource
import java.io.File
import java.nio.file.Path

/**
 * Holds every `wow.*` configuration key of the host, its map leaves, and every module shipping its own metadata to its
 * compatibility level ([ConfigurationKeyLevels], Article 10 of the constitution, #10497):
 *
 * - Every key in metadata is either listed as [KeyLevel.PROMISED] (with a non-blank reason) or marked in its metadata
 *   description as [KeyLevel.TUNING] or [KeyLevel.EXPERIMENTAL] (and matches [ConfigurationKeyLevels]).
 * - No entry in [ConfigurationKeyLevels.promised] or [ConfigurationKeyLevels.experimental] outlives its key.
 * - No shipped configuration file under `deploy/`, `examples/`, or `platform/` sets a [KeyLevel.TUNING] key (in YAML,
 *   `.properties`, kustomize literals, environment variables, `--wow.*` / `-Dwow.*` flags, or `WOW_*` / flag tokens in
 *   Helm templates; marked [KeyLevel.EXPERIMENTAL] keys such as `wow.cosec.mode` or `wow.bff.datasets.*` are allowed).
 */
class KeyLevelTest {
    private val repoRoot: File = Path.of("../..").toAbsolutePath().normalize().toFile()

    @Test
    fun `every committed key should match its declared level and have a reason when promised`() {
        val properties = loadProperties(repoRoot)
        auditMetadata(properties, ConfigurationKeyLevels.DEFAULT).assert().isEmpty()
    }

    @Test
    fun `shipped configuration under deploy, examples and platform should set no tuning key`() {
        val properties = loadProperties(repoRoot)
        val tuning = properties.keys.filter { ConfigurationKeyLevels.DEFAULT.levelOf(it) == KeyLevel.TUNING }.toSet()
        tuning.assert().isNotEmpty()
        auditShippedConfigs(repoRoot, tuning).assert().isEmpty()
    }

    @Test
    fun `auditMetadata should fail on every bad classification and metadata mismatch`() {
        val levels = ConfigurationKeyLevels(
            promised = mapOf(
                "wow.promised.ok" to PromisedKey(PromisedReason.SWITCH_OR_POLICY, "operator switch"),
                "wow.promised.blank" to PromisedKey(PromisedReason.SWITCH_OR_POLICY, "   "),
                "wow.promised.gone" to PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "removed key"),
                "wow.promised.mismatch" to PromisedKey(PromisedReason.SWITCH_OR_POLICY, "marked wrong"),
                "wow.both.levels" to PromisedKey(PromisedReason.SWITCH_OR_POLICY, "duplicate"),
            ),
            experimental = mapOf(
                "wow.exp.ok" to "experimental module",
                "wow.exp.blank" to "   ",
                "wow.exp.gone" to "removed experimental key",
                "wow.both.levels" to "duplicate",
            ),
        )
        val properties = mapOf(
            "wow.promised.ok" to "Operator switch.",
            "wow.promised.blank" to "Missing reason.",
            "wow.promised.mismatch" to "Switch. ${ConfigurationKeyLevels.TUNING_MARK}",
            "wow.both.levels" to "Duplicate.",
            "wow.exp.ok" to "Feature. ${ConfigurationKeyLevels.EXPERIMENTAL_MARK}",
            "wow.exp.blank" to "Blank. ${ConfigurationKeyLevels.EXPERIMENTAL_MARK}",
            "wow.tuning.ok" to "Batch size. ${ConfigurationKeyLevels.TUNING_MARK}",
            "wow.unmarked.drift" to "Neither listed as promised nor marked as tuning.",
        )

        auditMetadata(properties, levels).assert().containsExactlyInAnyOrder(
            "unmarked key not listed as promised: wow.unmarked.drift",
            "promised key has blank reason: wow.promised.blank",
            "experimental key has blank reason: wow.exp.blank",
            "listed key no longer exists in metadata: wow.promised.gone",
            "listed key no longer exists in metadata: wow.exp.gone",
            "key listed as both promised and experimental: wow.both.levels",
            "key wow.promised.mismatch is marked TUNING in metadata but declared PROMISED",
        )
        // Missing KDoc stays blank so ConfigurationMetadata.undocumented() still catches undocumented tuning keys.
        levels.markDescription("wow.tuning.new", null).assert().isNull()
        levels.markDescription("wow.tuning.new", "   ").assert().isEqualTo("   ")
    }

    @Test
    fun `auditShippedConfigs should catch relaxed YAML, flow maps, map-leaf env vars, templates, CLI flags, and properties`(
        @TempDir tempDir: File,
    ) {
        writeFixture(
            tempDir,
            "deploy/svc/values.yaml",
            "env:\n  - name: WOW_LOG_PARTITIONS\n    value: \"64\"\n" +
                "  - name: \"WOW_CLICKHOUSE_SINK_BATCHSIZE\" # comment\n    value: \"500\"\n" +
                "  - {name: WOW_STORES_MAIN_QUERY_MAXCONCURRENT, value: \"8\"}\n" +
                "settings:\n  wow:\n    cosec:\n      mode: gateway\n" +
                "    bff:\n      datasets:\n        prefix: /api/datasets\n",
        )
        writeFixture(
            tempDir,
            "deploy/helm/wow-service/templates/_helpers.tpl",
            "{{- \$env := dict \"WOW_CLUSTER_LEASE_TTL\" \"15s\" }}\n",
        )
        writeFixture(
            tempDir,
            "deploy/app/kustomization.yaml",
            "configMapGenerator:\n  - literals:\n      - WOW_NODE_SAMPLEINTERVAL=5s\n" +
                "args:\n  - --wow.cluster.renew-interval=2s\n",
        )
        writeFixture(
            tempDir,
            "examples/shop/src/main/resources/application.yaml",
            "wow:\n  cosec:\n    mode: disabled\n  cluster: { leaseTtl: 15s }\n---\n" +
                "wow:\n  stores:\n    \"main.store\":\n      type: postgres\n      query:\n        max_concurrent: 8\n",
        )
        writeFixture(
            tempDir,
            "platform/ops/src/main/resources/application.properties",
            "wow.node.sampleInterval=5s\n",
        )
        writeFixture(
            tempDir,
            "examples/shop/src/test/resources/application.yaml",
            "wow:\n  cluster:\n    lease-ttl: 1s\n",
        )

        val tuning = setOf(
            "wow.clickhouse.sink.batch-size",
            "wow.cluster.lease-ttl",
            "wow.cluster.renew-interval",
            "wow.stores.<name>.query.max-concurrent",
            "wow.node.sample-interval",
        )
        auditShippedConfigs(tempDir, tuning).assert().containsExactlyInAnyOrder(
            "deploy/svc/values.yaml: WOW_CLICKHOUSE_SINK_BATCHSIZE (tuning key wow.clickhouse.sink.batch-size)",
            "deploy/svc/values.yaml: WOW_STORES_MAIN_QUERY_MAXCONCURRENT " +
                "(tuning key wow.stores.<name>.query.max-concurrent)",
            "deploy/helm/wow-service/templates/_helpers.tpl: WOW_CLUSTER_LEASE_TTL (tuning key wow.cluster.lease-ttl)",
            "deploy/app/kustomization.yaml: WOW_NODE_SAMPLEINTERVAL (tuning key wow.node.sample-interval)",
            "deploy/app/kustomization.yaml: wow.cluster.renew-interval (tuning key wow.cluster.renew-interval)",
            "examples/shop/src/main/resources/application.yaml: wow.cluster.leaseTtl (tuning key wow.cluster.lease-ttl)",
            "examples/shop/src/main/resources/application.yaml: wow.stores.main.store.query.max_concurrent " +
                "(tuning key wow.stores.<name>.query.max-concurrent)",
            "platform/ops/src/main/resources/application.properties: wow.node.sampleInterval " +
                "(tuning key wow.node.sample-interval)",
        )
    }

    @Test
    fun `auditShippedConfigs should catch bracketed map keys and ConfigMap block scalars`(@TempDir tempDir: File) {
        writeFixture(
            tempDir,
            "deploy/app/configmap.yaml",
            "apiVersion: v1\nkind: ConfigMap\ndata:\n  application.yaml: |\n    wow:\n      log:\n        max-batch: 16\n" +
                "  extra.properties: |\n    wow.subscriptions.[shop.Saga.on].retry.max-backoff=5s\n",
        )
        writeFixture(
            tempDir,
            "examples/shop/src/main/resources/application.yaml",
            "wow:\n  subscriptions:\n    \"[shop.Saga.on]\":\n      retry:\n        max-backoff: 5s\n",
        )
        writeFixture(
            tempDir,
            "platform/ops/src/main/resources/application.properties",
            "wow.subscriptions[shop.Other.on].retry.maxBackoff=5s\n",
        )

        val tuning = setOf(
            "wow.log.max-batch",
            "wow.subscriptions.[<context>.<name>].retry.max-backoff",
        )
        auditShippedConfigs(tempDir, tuning).assert().containsExactlyInAnyOrder(
            "deploy/app/configmap.yaml: wow.log.max-batch (tuning key wow.log.max-batch)",
            "deploy/app/configmap.yaml: wow.subscriptions.[shop.Saga.on].retry.max-backoff " +
                "(tuning key wow.subscriptions.[<context>.<name>].retry.max-backoff)",
            "examples/shop/src/main/resources/application.yaml: wow.subscriptions[shop.Saga.on].retry.max-backoff " +
                "(tuning key wow.subscriptions.[<context>.<name>].retry.max-backoff)",
            "platform/ops/src/main/resources/application.properties: wow.subscriptions[shop.Other.on].retry.maxBackoff " +
                "(tuning key wow.subscriptions.[<context>.<name>].retry.max-backoff)",
        )
    }

    @Test
    fun `auditShippedConfigs should fail on malformed YAML outside Helm templates`(@TempDir tempDir: File) {
        writeFixture(tempDir, "deploy/broken/values.yaml", "wow:\n  log: [unterminated\n")
        writeFixture(
            tempDir,
            "deploy/helm/wow-service/templates/deployment.yaml",
            "apiVersion: apps/v1\nmetadata:\n  name: {{ include \"wow.fullname\" . }}\n",
        )
        val violations = auditShippedConfigs(tempDir, setOf("wow.log.max-batch"))
        violations.assert().hasSize(1)
        violations.single().assert().startsWith("deploy/broken/values.yaml: failed to parse yaml:")
    }

    private fun writeFixture(root: File, relative: String, content: String) {
        File(root, relative).apply {
            parentFile.mkdirs()
            writeText(content)
        }
    }

    private companion object {
        const val MODULE_METADATA_SUFFIX: String = "src/main/resources/META-INF/spring-configuration-metadata.json"
        const val MAPS_METADATA_PATH: String = "host/spring-boot/src/test/resources/configuration-maps.json"
        val SHIPPED_ROOTS: List<String> = listOf("deploy", "examples", "platform")
        val SKIPPED_WALK_DIRS: Set<String> = setOf("build", "node_modules")
        val SKIPPED_SHIPPED_DIRS: Set<String> = setOf(
            "build",
            "node_modules",
            "test",
            "tests",
            "integrationTest",
            "clusterTest",
        )
        val SHIPPED_EXTENSIONS: Set<String> = setOf("yaml", "yml", "properties", "tpl")
        val ENV_TOKEN: Regex = Regex("""\b(WOW_[A-Z0-9_]+)\b""")
        val CLI_FLAG_TOKEN: Regex = Regex("""(?:--|-D)(wow\.[A-Za-z0-9._\[\]-]+)""")
        val PLACEHOLDER_SEGMENT: Regex = Regex("""^(?:<[^>]+>|\[[^\]]+])$""")
        val EMBEDDED_WOW_HINT: Regex = Regex("""(?i)(?:"wow"|wow)\s*:|wow\.""")
        val YAML_LOADER: YamlPropertySourceLoader = YamlPropertySourceLoader()
        val PROPERTIES_LOADER: PropertiesPropertySourceLoader = PropertiesPropertySourceLoader()

        fun loadProperties(root: File): Map<String, String> = buildMap {
            val files = root.walkTopDown()
                .onEnter { dir -> dir == root || (dir.name !in SKIPPED_WALK_DIRS && !dir.name.startsWith(".")) }
                .filter { it.isFile && it.invariantSeparatorsPath.endsWith(MODULE_METADATA_SUFFIX) }
                .sortedBy { it.invariantSeparatorsPath }
                .toList() + File(root, MAPS_METADATA_PATH)
            files.forEach { file ->
                val document = WowJson.mapper.readTree(file.readText())
                document["properties"]?.forEach { property ->
                    put(property["name"].asString(), property["description"]?.asString().orEmpty())
                }
            }
        }

        fun auditMetadata(properties: Map<String, String>, levels: ConfigurationKeyLevels): List<String> {
            val violations = mutableListOf<String>()
            levels.promised.forEach { (key, info) ->
                if (info.note.isBlank()) violations += "promised key has blank reason: $key"
                if (key !in properties) violations += "listed key no longer exists in metadata: $key"
            }
            levels.experimental.forEach { (key, note) ->
                if (note.isBlank()) violations += "experimental key has blank reason: $key"
                if (key !in properties) violations += "listed key no longer exists in metadata: $key"
            }
            levels.promised.keys.intersect(levels.experimental.keys).forEach { key ->
                violations += "key listed as both promised and experimental: $key"
            }
            properties.forEach { (key, description) ->
                val committed = ConfigurationKeyLevels.levelOfDescription(description)
                val declared = levels.levelOf(key)
                when {
                    committed == KeyLevel.PROMISED && key !in levels.promised ->
                        violations += "unmarked key not listed as promised: $key"

                    committed != declared ->
                        violations += "key $key is marked $committed in metadata but declared $declared"
                }
            }
            return violations
        }

        fun auditShippedConfigs(root: File, tuningKeys: Set<String>): List<String> {
            val keyMatchers = tuningKeys.sorted().map { key -> key to relaxedKeyPattern(key) }
            val envMatchers = tuningKeys.sorted().map { key -> key to relaxedEnvPattern(key) }
            val violations = linkedSetOf<String>()
            SHIPPED_ROOTS.map { File(root, it) }.filter { it.isDirectory }.forEach { dir ->
                dir.walkTopDown()
                    .onEnter { current ->
                        current == dir || (current.name !in SKIPPED_SHIPPED_DIRS && !current.name.startsWith("."))
                    }
                    .filter { it.isFile && it.extension in SHIPPED_EXTENSIONS && it.name != "Chart.yaml" }
                    .sortedBy { it.invariantSeparatorsPath }
                    .forEach { file ->
                        val relative = file.relativeTo(root).invariantSeparatorsPath
                        auditFile(file, relative, keyMatchers, envMatchers, violations)
                    }
            }
            return violations.toList()
        }

        private fun auditFile(
            file: File,
            relative: String,
            keyMatchers: List<Pair<String, Regex>>,
            envMatchers: List<Pair<String, Regex>>,
            violations: MutableSet<String>,
        ) {
            extractStructuredKeys(file, relative, violations).forEach { key ->
                val normalized = relaxedDotted(key)
                keyMatchers.firstOrNull { (_, pattern) -> pattern.matches(normalized) }?.let { (tuning, _) ->
                    violations += "$relative: $key (tuning key $tuning)"
                }
            }
            val raw = file.readText()
            raw.lineSequence()
                .filterNot { it.trimStart().startsWith("#") }
                .forEach { line ->
                    val code = stripInlineComment(line)
                    ENV_TOKEN.findAll(code).forEach { match ->
                        val variable = match.groupValues[1]
                        val relaxedVar = relaxedFlat(variable)
                        envMatchers.firstOrNull { (_, pattern) -> pattern.matches(relaxedVar) }?.let { (tuning, _) ->
                            violations += "$relative: $variable (tuning key $tuning)"
                        }
                    }
                    CLI_FLAG_TOKEN.findAll(code).forEach { match ->
                        val flag = match.groupValues[1]
                        val normalized = relaxedDotted(flag)
                        keyMatchers.firstOrNull { (_, pattern) -> pattern.matches(normalized) }?.let { (tuning, _) ->
                            violations += "$relative: $flag (tuning key $tuning)"
                        }
                    }
                }
        }

        private fun stripInlineComment(line: String): String {
            var quote: Char? = null
            for (i in line.indices) {
                val ch = line[i]
                when {
                    quote != null -> if (ch == quote) quote = null
                    ch == '"' || ch == '\'' -> quote = ch
                    ch == '#' && (i == 0 || line[i - 1].isWhitespace()) -> return line.substring(0, i)
                }
            }
            return line
        }

        private fun extractStructuredKeys(
            file: File,
            relative: String,
            violations: MutableSet<String>,
        ): List<String> {
            val loader = when (file.extension) {
                "yaml", "yml" -> YAML_LOADER
                "properties" -> PROPERTIES_LOADER
                else -> return emptyList()
            }
            val isTemplate = "/templates/" in "/$relative"
            val sources = runCatching {
                loader.load(file.name, FileSystemResource(file))
            }.getOrElse { error ->
                if (!isTemplate) {
                    violations += "$relative: failed to parse ${file.extension}: ${error.message}"
                }
                return emptyList()
            }
            return collectWowKeys(sources)
        }

        private fun collectWowKeys(sources: List<PropertySource<*>>): List<String> {
            val keys = mutableListOf<String>()
            sources.filterIsInstance<EnumerablePropertySource<*>>().forEach { source ->
                source.propertyNames.forEach { name ->
                    wowPathOf(name)?.let(keys::add)
                    val value = source.getProperty(name) as? String ?: return@forEach
                    if (EMBEDDED_WOW_HINT.containsMatchIn(value)) {
                        extractEmbeddedKeys(name, value).forEach(keys::add)
                    }
                }
            }
            return keys
        }

        private fun extractEmbeddedKeys(name: String, content: String): List<String> {
            val resource = ByteArrayResource(content.toByteArray(Charsets.UTF_8))
            val loaders = if (name.endsWith(".properties", ignoreCase = true)) {
                listOf(PROPERTIES_LOADER)
            } else {
                listOf(YAML_LOADER, PROPERTIES_LOADER)
            }
            for (loader in loaders) {
                val parsed = runCatching { loader.load(name, resource) }.getOrNull() ?: continue
                val found = parsed.filterIsInstance<EnumerablePropertySource<*>>()
                    .flatMap { it.propertyNames.asList() }
                    .mapNotNull(::wowPathOf)
                if (found.isNotEmpty()) return found
            }
            return emptyList()
        }

        private fun wowPathOf(name: String): String? {
            val lower = name.lowercase()
            return when {
                lower.startsWith("wow.") -> name
                ".wow." in lower -> name.substring(lower.indexOf(".wow.") + 1)
                else -> null
            }
        }

        fun relaxedKeyPattern(key: String): Regex {
            val segments = splitSegments(key)
            val pattern = segments.joinToString("""\.""") { segment ->
                if (PLACEHOLDER_SEGMENT.matches(segment)) {
                    """(?:\[[^\]]+]|.+?)"""
                } else {
                    Regex.escape(relaxedFlat(segment))
                }
            }
            return Regex("^$pattern$")
        }

        fun relaxedEnvPattern(key: String): Regex {
            val segments = splitSegments(key)
            val pattern = segments.joinToString("") { segment ->
                if (PLACEHOLDER_SEGMENT.matches(segment)) {
                    """[a-z0-9]+"""
                } else {
                    Regex.escape(relaxedFlat(segment))
                }
            }
            return Regex("^$pattern$")
        }

        fun relaxedDotted(key: String): String =
            splitSegments(key).joinToString(".") { segment ->
                if (segment.startsWith("[") && segment.endsWith("]")) segment else relaxedFlat(segment)
            }

        fun splitSegments(key: String): List<String> {
            val segments = mutableListOf<String>()
            val current = StringBuilder()
            var depth = 0
            for (ch in key) {
                when {
                    ch == '[' || ch == '<' -> {
                        if (depth == 0 && current.isNotEmpty()) {
                            segments += current.toString()
                            current.clear()
                        }
                        depth++
                        current.append(ch)
                    }

                    ch == ']' || ch == '>' -> {
                        depth = (depth - 1).coerceAtLeast(0)
                        current.append(ch)
                    }

                    ch == '.' && depth == 0 -> {
                        if (current.isNotEmpty()) {
                            segments += current.toString()
                            current.clear()
                        }
                    }

                    else -> current.append(ch)
                }
            }
            if (current.isNotEmpty()) segments += current.toString()
            return segments
        }

        fun relaxedFlat(name: String): String = name.lowercase().replace(".", "").replace("-", "").replace("_", "")
    }
}
