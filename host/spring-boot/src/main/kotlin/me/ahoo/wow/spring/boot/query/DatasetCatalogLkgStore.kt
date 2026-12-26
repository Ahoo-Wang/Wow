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

package me.ahoo.wow.spring.boot.query

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.query.dataset.CatalogDatasetPublications
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spring.boot.http.ShownEndpoint
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Persists and loads Last-Known-Good (LKG) catalog publication snapshots atomically using a sibling temp file and
 * `ATOMIC_MOVE` so a crash mid-write never leaves a truncated snapshot on disk.
 */
internal class DatasetCatalogLkgStore(val path: Path) {
    fun save(snapshot: CatalogDatasetPublications.LkgSnapshot) {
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
    fun load(): CatalogDatasetPublications.LkgSnapshot? {
        val absolute = path.toAbsolutePath().normalize()
        if (!Files.exists(absolute)) return null
        return try {
            WowJson.mapper.readValue(Files.readAllBytes(absolute), CatalogDatasetPublications.LkgSnapshot::class.java)
        } catch (failure: Exception) {
            logger.warn {
                "Failed to read dataset catalog LKG snapshot from [$absolute] (${parseFailureReason(failure)}); " +
                    "ignoring."
            }
            null
        }
    }

    internal companion object {
        private const val DIGEST_BYTES = 8
        private val logger = KotlinLogging.logger {}

        /**
         * Resolves `<basePath>.<digest>` for [options], where `<digest>` is the first 16 hex digits of the SHA-256 of
         * the selection address (endpoint without user info, `app`, `contexts`, `tags`, and `channel`, never `since`
         * or `headers`).
         */
        internal fun pathFor(basePath: Path, options: HostDatasetCatalogOptions): Path {
            val fileName = requireNotNull(basePath.fileName) { "LKG snapshot path [$basePath] has no file name." }
            val uri = ShownEndpoint.stripUserInfo(HttpCatalogFeedClient.buildUri(options, since = null))
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(uri.toString().toByteArray(StandardCharsets.UTF_8))
                .take(DIGEST_BYTES)
                .joinToString("") { "%02x".format(it) }
            return basePath.resolveSibling("$fileName.$digest")
        }
    }
}
