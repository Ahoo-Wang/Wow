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

package me.ahoo.wow.cocache

import io.mockk.mockk
import me.ahoo.cocache.api.Versioned
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.sink.CommitMark
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Golden fail-on-change guard for frozen CoCache shared cache and `state-views.txt` shapes (#8631):
 * - Shared Redis cache name (`wow.<context>.<aggregate>`) and percent-escaped `<tenantId>/<id>` key encoding via
 *   [StateViewCaches.rawSpecOf] and [StateViewCaches.textOf].
 * - The mark of the last commit written to a partition, its key and its value ([StateViewMarks]).
 * - Raw UTF-8 JSON state payload encoding/decoding via [RawStateCodec] (preserving additive fields and exact decimals)
 *   and local view projection via [StateViewCodec].
 * - `META-INF/wow/state-views.txt` resource path, `#format 1` header mark, shaded-jar concatenation, and format-mark
 *   enforcement in [ContractViews].
 *
 * Run with `-Dwow-test.snapshot.update=true` to intentionally rewrite the golden file after a deliberate format change.
 */
class CoCacheFrozenShapeGuardTest {
    @Test
    fun `CoCache shared namespace, encoded keys, raw JSON value, and state-views layout should match golden`() {
        val rawSpec = StateViewCaches.rawSpecOf(ORDER) { mockk(relaxed = true) }
        val keys = linkedMapOf(
            "plain" to StateKey("t1", "ord-1"),
            "default_tenant" to StateKey("default", "ord-1"),
            "slash_in_tenant" to StateKey("a/b", "c"),
            "slash_in_id" to StateKey("a", "b/c"),
            "percent_and_slash" to StateKey("a%2Fb/c", "d%e/f"),
        )
        val encodedKeys = keys.mapValues { (_, key) ->
            val fromSpec = rawSpec.keyEncoder.encode(key)
            fromSpec.assert().isEqualTo(StateViewCaches.textOf(key))
            fromSpec
        }

        val rawInput = """{"item":"coffee","quantity":2,"total":19.50,"additiveField":"v10.1"}"""
        val rawTree = WowJson.mapper.readTree(rawInput)
        val rawBytes = RawStateCodec.encode(rawTree)
        val decodedRaw = RawStateCodec.decode(rawBytes)
        decodedRaw.assert().isEqualTo(rawTree)
        val projected = StateViewCodec(OrderView::class.java).viewOf(decodedRaw)
        projected.assert().isEqualTo(OrderView("coffee", 2))

        val shadedList = buildString {
            appendLine(PeerContracts.STATE_VIEWS_MARK)
            appendLine(OrderView::class.java.name)
            appendLine()
            appendLine(PeerContracts.STATE_VIEWS_MARK)
            appendLine(CustomerView::class.java.name)
            appendLine(OrderView::class.java.name)
        }
        val discovered = ContractViews.onClassPath(ContractClassLoader(javaClass.classLoader, shadedList))
        discovered.assert().isEqualTo(mapOf(ORDER to OrderView::class.java, CUSTOMER to CustomerView::class.java))

        assertThrownBy<IllegalStateException> {
            ContractViews.onClassPath(ContractClassLoader(javaClass.classLoader, "${OrderView::class.java.name}\n"))
        }.hasMessageContaining("format none")
        assertThrownBy<IllegalStateException> {
            ContractViews.onClassPath(
                ContractClassLoader(javaClass.classLoader, "#format 2\n${OrderView::class.java.name}\n"),
            )
        }.hasMessageContaining("#format 2")

        val payload = linkedMapOf<String, Any?>(
            "cache_names" to linkedMapOf(
                "order" to rawSpec.name,
                "nested_context" to StateViewCaches.nameOf(AggregateType("eshop-ordering", "order-item")),
            ),
            "key_encoding" to encodedKeys,
            "raw_state_codec" to linkedMapOf(
                "codec" to rawSpec.codec.toString(),
                "encoded_utf8" to rawBytes.toString(Charsets.UTF_8),
                "projected_view" to linkedMapOf("item" to projected.item, "quantity" to projected.quantity),
            ),
            "commit_mark" to commitMark(rawSpec.keyEncoder.encode(MarkKey(3))),
            "state_views_manifest" to linkedMapOf(
                "resource" to PeerContracts.STATE_VIEWS_RESOURCE,
                "mark" to PeerContracts.STATE_VIEWS_MARK,
                "sample_file" to views(CustomerView::class.java.name, OrderView::class.java.name),
            ),
        )
        val rendered = WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload) + "\n"
        assertGolden(rendered, GOLDEN_DIR.resolve("cocache-shape.json"))
    }

    /** The mark of a commit in partition 3 under [key], which reads back as the commit it names. */
    private fun commitMark(key: String): Map<String, Any?> {
        val mark = CommitMark(ORDER.ref("a/b", "c"), 9, 1_766_400_000_000, "cmd-1", LogPosition(3, 42))
        val tree = StateViewMarks.treeOf(mark)
        StateViewMarks.markOf(MarkKey(3), Versioned(tree, 42)).assert().isEqualTo(mark)
        return linkedMapOf("key" to key, "encoded_utf8" to RawStateCodec.encode(tree).toString(Charsets.UTF_8))
    }

    private fun assertGolden(actual: String, file: Path) {
        if (UPDATE) {
            file.parent.createDirectories()
            file.writeText(actual)
            return
        }
        if (!file.exists()) {
            throw AssertionError("Missing golden file $file: run with -D$UPDATE_PROP=true to write it.")
        }
        actual.assert().describedAs("Frozen CoCache guard $file (rewrite with -D$UPDATE_PROP=true)")
            .isEqualTo(file.readText())
    }

    private companion object {
        const val UPDATE_PROP = "wow-test.snapshot.update"
        val UPDATE = System.getProperty(UPDATE_PROP).equals("true", ignoreCase = true)
        val GOLDEN_DIR: Path = Path.of("src/test/resources/frozen")
    }
}
