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

package me.ahoo.wow.elasticsearch.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/** How the record of a rewrite is read from an index mapping's `_meta`, and written to it (#10755). */
class ElasticsearchRewriteMetaTest {
    @Test
    fun `a record reads back as it was written, and a task is read but never written (#11672)`() {
        val both = listOf("state.a", "state.b")
        mapOf(
            RewriteMeta(both) to """{"fields":["state.a","state.b"]}""",
            RewriteMeta(both, covers = both, claim = "opaque") to
                """{"fields":["state.a","state.b"],"covers":["state.a","state.b"],"claim":"opaque"}""",
        ).forEach { (record, json) ->
            record.written().assert().isEqualTo(record)
            record.toJson().toString().assert().isEqualTo(json)
            RewriteMeta.read(WowJson.mapper.readTree(json)).assert().isEqualTo(record)
        }

        val task = """{"fields":["state.a","state.b"],"covers":["state.a"],"task":"$TASK"}"""
        val legacy = checkNotNull(RewriteMeta.read(WowJson.mapper.readTree(task)))
        legacy.assert().isEqualTo(RewriteMeta(both, covers = listOf("state.a"), task = TASK))
        legacy.run.assert().isEqualTo(TASK)
        legacy.written().assert().isEqualTo(RewriteMeta(both))
        legacy.claimed("opaque").assert().isEqualTo(RewriteMeta(both, covers = both, claim = "opaque"))
    }

    @Test
    fun `what is no record is read as none, and a run that is not whole as no run`() {
        RewriteMeta.read(null).assert().isNull()
        // The first is what a 10.0 release candidate wrote: it is not carried over.
        listOf("""["state.a"]""", """"state.a"""", "null", "{}", """{"fields":[]}""", """{"fields":"state.a"}""")
            .forEach { RewriteMeta.read(WowJson.mapper.readTree(it)).assert().describedAs(it).isNull() }
        listOf(
            """{"fields":["state.a"],"claim":"opaque"}""",
            """{"fields":["state.a"],"covers":["state.a"]}""",
            """{"fields":["state.a"],"covers":["state.a"],"claim":" "}""",
            """{"fields":["state.a"],"covers":["state.a"],"task":"node:1","claim":"opaque"}""",
        ).forEach {
            RewriteMeta.read(WowJson.mapper.readTree(it)).assert().describedAs(it)
                .isEqualTo(RewriteMeta(listOf("state.a")))
        }
    }

    @Test
    fun `an index that owes nothing has no entry, and the indices behind one name have one record`() {
        fun mapping(rewrite: RewriteMeta?): ElasticsearchIndexMapping {
            val meta = ElasticsearchIndexMapping.metaWithRewrite(emptyMap(), rewrite)
            return ElasticsearchIndexMapping.from(INDEX, typeMappingOf("""{"_meta":$meta,"properties":{}}"""))
        }
        ElasticsearchIndexMapping.metaWithRewrite(emptyMap(), RewriteMeta(emptyList()))
            .has(ElasticsearchIndices.META_REWRITE).assert().isFalse()

        val claimed = RewriteMeta(listOf("state.a"), covers = listOf("state.a"), claim = "opaque")
        val owing = RewriteMeta(listOf("state.a", "state.b"))
        // What any of them owes, and the run one of them names.
        val indices = mapOf("1" to mapping(claimed), "2" to mapping(null), "3" to mapping(owing))
        ElasticsearchIndexMapping.common(INDEX, indices).rewriteMeta.assert()
            .isEqualTo(RewriteMeta(listOf("state.a", "state.b"), covers = listOf("state.a"), claim = "opaque"))
        // A task a release candidate recorded comes before a claim.
        val running = RewriteMeta(listOf("state.b"), covers = listOf("state.b"), task = TASK)
        RewriteMeta.merged(listOf(claimed, running)).assert()
            .isEqualTo(RewriteMeta(listOf("state.a", "state.b"), covers = listOf("state.b"), task = TASK))
    }

    private companion object {
        const val INDEX = "wow_snapshot__shop__order"

        /** A task a 10.0 release candidate had the server run. */
        const val TASK = "node:1"
    }
}
