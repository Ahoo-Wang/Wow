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

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** Pages that go on until the row ends them. */
internal class HeldPages {
    val began = CompletableDeferred<Unit>()
    val end = CompletableDeferred<PagedRewriteResult>()

    suspend fun run(): PagedRewriteResult {
        began.complete(Unit)
        return end.await()
    }
}

/**
 * One node of a service whose nodes share the mapping in [store], and nothing else: its clock is its own, which the row
 * moves. What each of its runs covers as its pages begin is added to [runs], and its looks run in [scope].
 */
internal class RewriteNode(
    private val store: FakeMappingStore,
    runs: MutableList<List<String>>,
    scope: CoroutineScope,
) {
    val time = TestTimeSource()

    /** Whether mapping writes are acknowledged by every node of the cluster. */
    @Volatile
    var acknowledged: Boolean = true

    /** Runs once, before the node's next write of the mapping lands. */
    @Volatile
    var beforePut: () -> Unit = {}

    /** Runs while the node waits for its claim to stand. */
    @Volatile
    var whileClaimed: suspend () -> Unit = {}

    /** Runs once, after the node's next write of the mapping lands, throwing if non-null. */
    @Volatile
    var failAfterPut: (() -> Exception?) = { null }

    /** The node's rewrite in pages: one that ends at once, unless told otherwise. */
    @Volatile
    var pages: suspend (onPage: suspend () -> Boolean) -> PagedRewriteResult = { PagedRewriteResult(updated = 3) }

    val client: ElasticsearchAsyncClient = store.client(
        onPut = {
            val hook = beforePut
            beforePut = {}
            hook()
            acknowledged
        },
        afterPut = {
            val failure = failAfterPut()
            failAfterPut = { null }
            if (failure != null) throw failure
        },
    )

    private val records =
        ElasticsearchRewriteRecords(client, ElasticsearchIndexMappingResolver(client), listOf("state."))

    val rewrites = ElasticsearchRewrites(
        rewrite = { _, onPage ->
            runs += store.rewrite()?.covers.orEmpty()
            pages(onPage)
        },
        records = records,
        scope = scope,
        timeSource = time,
        pause = { whileClaimed() },
    )

    val owes: Boolean get() = rewrites.owes(INDEX)

    val freshness: FreshnessSignal? get() = rewrites.freshness(INDEX)

    /** Maps [field], as the load of a new release's schema does: the look at the rewrite it owes, once mapped. */
    suspend fun owe(field: String): Job? {
        val name = field.removePrefix("state.")
        val mapping = """{"properties":{"state":{"properties":{"$name":{"type":"keyword"}}}}}"""
        return rewrites.owe(INDEX, listOf(field)) {
            records.putOwing(INDEX, WowJson.mapper.readTree(mapping) as ObjectNode, listOf(field))
        }
    }

    /** Maps [field], and ends the look at the rewrite it owes. */
    suspend fun map(field: String) {
        owe(field)?.join()
    }

    /** Loads a schema whose fields the index maps already: the look at the rewrite the index owes. */
    fun load(): Job = checkNotNull(rewrites.resume(INDEX, store.owedRewrites()))

    /** A query of the index, [after] the last: the look it launches, if one is due, has ended. */
    suspend fun look(after: Duration = 10.seconds) {
        time += after
        rewrites.follow(INDEX)?.join()
    }

    companion object {
        const val INDEX = "wow_snapshot__shop__order"
    }
}
