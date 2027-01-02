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

package me.ahoo.wow.analytics.catalog.client

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat

/**
 * The Last-Known-Good copy of what a node applied, for a start while the catalog is unreachable. [schemaVersion] is the
 * version of the file's own shape, raised only by an incompatible change of it.
 */
internal data class LkgSnapshot(
    val schemaVersion: Int = SCHEMA_VERSION,
    val channel: String = DatasetCatalogProperties.DEFAULT_CHANNEL,
    val cursor: Long = 0L,
    val savedAt: Long = 0L,
    val datasets: List<Publication> = emptyList(),
) {
    internal companion object {
        /** The version this node writes, and the only one it reads. */
        const val SCHEMA_VERSION: Int = 1
    }
}

/**
 * Saves and loads [LkgSnapshot] atomically, by a sibling temp file and `ATOMIC_MOVE`, so a crash mid-write never leaves
 * a truncated copy on disk.
 *
 * A copy whose `schemaVersion` is missing or not [LkgSnapshot.SCHEMA_VERSION] is not read: the node waits for the
 * catalog rather than guess what the copy protects. One without a list of datasets is not read either: a broken copy is
 * no empty catalog. A copy's age is no reason to refuse it, however old: a catalog that stays down must not take the
 * datasets with it.
 */
internal class DatasetCatalogLkgStore(val path: Path) {
    fun save(snapshot: LkgSnapshot) {
        val absolute = path.toAbsolutePath().normalize()
        val parent = requireNotNull(absolute.parent) { "LKG snapshot path [$path] has no parent directory." }
        Files.createDirectories(parent)
        val tmp = Files.createTempFile(parent, ".wow-dataset-lkg-", ".tmp")
        var moved = false
        try {
            Files.write(tmp, WowJson.mapper.writeValueAsBytes(snapshot))
            try {
                Files.move(tmp, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, absolute, StandardCopyOption.REPLACE_EXISTING)
            }
            moved = true
        } finally {
            if (!moved) runCatching { Files.deleteIfExists(tmp) }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Corrupt LKG must never crash startup; fall back to live sync.
    fun load(): LkgSnapshot? {
        val absolute = path.toAbsolutePath().normalize()
        if (!Files.exists(absolute)) return null
        return try {
            val tree = CatalogFeedReading.readTree(Files.readAllBytes(absolute))
            val refusal = refusalOf(tree)
            if (refusal == null) {
                WowJson.mapper.treeToValue(tree, LkgSnapshot::class.java)
            } else {
                warnIgnored(absolute, refusal)
                null
            }
        } catch (failure: Exception) {
            warnIgnored(absolute, parseFailureReason(failure))
            null
        }
    }

    private fun warnIgnored(file: Path, reason: String) {
        logger.warn { "Failed to read dataset catalog LKG snapshot from [$file] ($reason); ignoring." }
    }

    /** Why [tree] is no copy this node reads, or null when it is one. It never repeats a value but a version number. */
    private fun refusalOf(tree: JsonNode): String? {
        if (!tree.isObject) return "it is not a JSON object"
        val version = tree.get(SCHEMA_VERSION_MEMBER)
        return when {
            version == null || version.isNull -> "it has no $SCHEMA_VERSION_MEMBER"
            !version.isIntegralNumber || !version.canConvertToInt() -> "its $SCHEMA_VERSION_MEMBER is not an integer"
            version.intValue() != LkgSnapshot.SCHEMA_VERSION ->
                "its $SCHEMA_VERSION_MEMBER is ${version.intValue()}, where this node reads ${LkgSnapshot.SCHEMA_VERSION}"
            tree.get(CatalogFeedReading.DATASETS)?.isArray != true ->
                "it has no list of ${CatalogFeedReading.DATASETS}"
            else -> null
        }
    }

    internal companion object {
        private const val DIGEST_BYTES = 8
        private const val SCHEMA_VERSION_MEMBER = "schemaVersion"
        private val logger = KotlinLogging.logger {}

        /**
         * Resolves `<basePath>.<digest>` for [options], where `<digest>` is the first 16 hex digits of the SHA-256 of
         * the selection address (endpoint without user info, `app`, `contexts`, `tags`, and `channel`, never `since`
         * or `headers`).
         */
        internal fun pathFor(basePath: Path, options: DatasetCatalogOptions): Path {
            val fileName = requireNotNull(basePath.fileName) { "LKG snapshot path [$basePath] has no file name." }
            val uri = ShownEndpoint.stripUserInfo(HttpCatalogFeedClient.buildUri(options, since = null))
            val digest = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray(StandardCharsets.UTF_8)),
                0,
                DIGEST_BYTES,
            )
            return basePath.resolveSibling("$fileName.$digest")
        }
    }
}
