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

package me.ahoo.wow.postgres.ledger

import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.AwaitedReceipts
import me.ahoo.wow.spi.ledger.ReceiptMark
import tools.jackson.databind.JsonNode

/**
 * The failure ledger's `awaited` column: what an entry awaits as one JSON object, `{"version": 3, "retries": 2,
 * "automatic": true, "commands": ["c-1"], "receipt": {"partition": 0, "position": 41, "incarnation": "…"},
 * "skippedVersions": [1, 2], "coveredVersions": [4]}`. The commands and the versions are in order, so equal values are
 * equal texts; `receipt` is left out when none was answered, its `incarnation` when its source tells none, and
 * `skippedVersions` / `coveredVersions` when empty. A member this version does not know is passed over.
 */
internal object PostgresAwaitedReceipts {
    fun textOf(awaited: AwaitedReceipts): String {
        val node = WowJson.mapper.createObjectNode()
            .put(VERSION, awaited.version)
            .put(RETRIES, awaited.retries)
            .put(AUTOMATIC, awaited.automatic)
        val commands = node.putArray(COMMANDS)
        awaited.commands.sorted().forEach { commands.add(it) }
        awaited.receipt?.let { mark ->
            val receipt = node.putObject(RECEIPT)
                .put(PARTITION, mark.partition)
                .put(POSITION, mark.position)
            mark.incarnation?.let { receipt.put(INCARNATION, it) }
        }
        if (awaited.skippedVersions.isNotEmpty()) {
            val versions = node.putArray(SKIPPED_VERSIONS)
            awaited.skippedVersions.sorted().forEach { versions.add(it) }
        }
        if (awaited.coveredVersions.isNotEmpty()) {
            val versions = node.putArray(COVERED_VERSIONS)
            awaited.coveredVersions.sorted().forEach { versions.add(it) }
        }
        return WowJson.mapper.writeValueAsString(node)
    }

    fun awaitedOf(text: String): AwaitedReceipts {
        val node = WowJson.mapper.readTree(text)
        val commands = node.get(COMMANDS)
        return AwaitedReceipts(
            version = node.get(VERSION).asInt(),
            retries = node.get(RETRIES).asInt(),
            automatic = node.get(AUTOMATIC).asBoolean(),
            commands = (0 until commands.size()).mapTo(LinkedHashSet()) { commands.get(it).asString() },
            receipt = node.get(RECEIPT)?.let(::markOf),
            skippedVersions = node.get(SKIPPED_VERSIONS)?.let(::versionsOf).orEmpty(),
            coveredVersions = node.get(COVERED_VERSIONS)?.let(::versionsOf).orEmpty(),
        )
    }

    private fun versionsOf(node: JsonNode): Set<Int> =
        (0 until node.size()).mapTo(LinkedHashSet()) { node.get(it).asInt() }

    private fun markOf(node: JsonNode): ReceiptMark = ReceiptMark(
        partition = node.get(PARTITION).asInt(),
        position = node.get(POSITION).asLong(),
        incarnation = node.get(INCARNATION)?.asString(),
    )

    private const val VERSION = "version"
    private const val RETRIES = "retries"
    private const val AUTOMATIC = "automatic"
    private const val COMMANDS = "commands"
    private const val RECEIPT = "receipt"
    private const val PARTITION = "partition"
    private const val POSITION = "position"
    private const val INCARNATION = "incarnation"
    private const val SKIPPED_VERSIONS = "skippedVersions"
    private const val COVERED_VERSIONS = "coveredVersions"
}
