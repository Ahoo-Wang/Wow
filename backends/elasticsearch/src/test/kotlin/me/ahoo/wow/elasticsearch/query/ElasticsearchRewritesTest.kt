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
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorCause
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.RefreshRequest
import co.elastic.clients.elasticsearch.indices.RefreshResponse
import co.elastic.clients.elasticsearch.tasks.ElasticsearchTasksAsyncClient
import co.elastic.clients.elasticsearch.tasks.GetTasksRequest
import co.elastic.clients.elasticsearch.tasks.GetTasksResponse
import co.elastic.clients.json.JsonData
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Function
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * How a rewrite an index owes is followed (#8953): its task looked at once each interval whatever the queries, done
 * once it ended clean, run again after a back-off when it did not and a run again may end otherwise, given up when a
 * document does not fit the mapping. The cluster is a mock that answers the task as each row sets it.
 */
class ElasticsearchRewritesTest {
    private val time = TestTimeSource()
    private val refreshes = AtomicInteger()
    private val reads = AtomicInteger()
    private val started = CopyOnWriteArrayList<List<String>>()

    /** What the next reads of the task answer, in order; the last one stays. */
    private val answers = ArrayDeque<() -> CompletableFuture<GetTasksResponse>>()

    /** Whether the next start of a rewrite fails. */
    private var startFails = 0

    private val client: ElasticsearchAsyncClient = run {
        val indices = mockk<ElasticsearchIndicesAsyncClient>()
        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } answers {
            refreshes.incrementAndGet()
            CompletableFuture.completedFuture(mockk<RefreshResponse>())
        }
        val tasks = mockk<ElasticsearchTasksAsyncClient>()
        every { tasks.get(any<Function<GetTasksRequest.Builder, ObjectBuilder<GetTasksRequest>>>()) } answers {
            reads.incrementAndGet()
            (if (answers.size > 1) answers.removeFirst() else answers.first()).invoke()
        }
        mockk {
            every { indices() } returns indices
            every { tasks() } returns tasks
        }
    }

    private val rewrites = ElasticsearchRewrites(
        client,
        { _, fields ->
            if (startFails > 0) {
                startFails--
                throw IOException("no connection")
            }
            started += fields
            "node:${started.size}"
        },
        time,
    )

    private fun status(
        completed: Boolean = true,
        response: String? = """{"updated":3,"failures":[]}""",
        error: ErrorCause? = null,
    ): () -> CompletableFuture<GetTasksResponse> = {
        CompletableFuture.completedFuture(
            mockk {
                every { completed() } returns completed
                every { error() } returns error
                every { response() } returns response?.let { JsonData.fromJson(it) }
            },
        )
    }

    private fun failing(failure: Throwable): () -> CompletableFuture<GetTasksResponse> =
        { CompletableFuture.failedFuture(failure) }

    private val gone = ElasticsearchException(
        "tasks.get",
        ErrorResponse.of {
            it.status(404).error { error -> error.type("resource_not_found_exception").reason("task not found") }
        },
    )

    private fun look() = runBlocking { rewrites.follow(INDEX) }

    @Test
    fun `a rewrite is started after a refresh, and its task is read once each interval whatever the queries`() {
        answers += status(completed = false)
        runBlocking { rewrites.owe(INDEX, listOf("state.name")) }
        listOf(refreshes.get(), started.size).assert().containsExactly(1, 1)

        repeat(5) { look() }
        reads.get().assert().isEqualTo(0)
        time += 10.seconds
        repeat(5) { look() }
        reads.get().assert().isEqualTo(1)
        rewrites.owes(INDEX).assert().isTrue()
    }

    @Test
    fun `a rewrite whose task ended clean is owed no more, and is not read again`() {
        answers += status()
        runBlocking { rewrites.owe(INDEX, listOf("state.name")) }
        time += 10.seconds
        look()

        rewrites.owes(INDEX).assert().isFalse()
        time += 10.seconds
        look()
        listOf(reads.get(), started.size).assert().containsExactly(1, 1)
    }

    @Test
    fun `a cancelled, lost or failed task runs again after a refresh and a back-off`() {
        val ends = listOf(
            status(response = """{"canceled":"by user request","failures":[]}"""),
            failing(gone),
            status(response = """{"failures":[{"index":"i","id":"1","status":429,"cause":{"type":"rejected"}}]}"""),
            status(response = null, error = ErrorCause.of { it.type("node_closed").reason("closed") }),
        )
        for (end in ends) {
            answers.clear()
            answers += end
            started.clear()
            refreshes.set(0)
            runBlocking { rewrites.owe(INDEX, listOf("state.name")) }
            time += 10.seconds
            look()
            // Not at once: after the back-off, at the next look a query makes.
            started.size.assert().isEqualTo(1)
            rewrites.owes(INDEX).assert().isTrue()
            answers.clear()
            answers += status()
            time += 10.seconds
            look()
            listOf(started.size, refreshes.get()).assert().containsExactly(2, 2)
            time += 10.seconds
            look()
            rewrites.owes(INDEX).assert().isFalse()
        }
    }

    @Test
    fun `a task a document did not fit the mapping of is given up, not run again`() {
        answers += status(response = """{"failures":[{"index":"i","id":"1","status":400,"cause":{"type":"mapper"}}]}""")
        runBlocking { rewrites.owe(INDEX, listOf("state.name")) }
        time += 10.seconds
        look()

        rewrites.owes(INDEX).assert().isFalse()
        time += 10.minutes()
        look()
        started.size.assert().isEqualTo(1)
    }

    @Test
    fun `a read of the task that fails keeps the debt for the next look, and runs nothing again`() {
        answers += failing(IOException("timed out"))
        answers += status()
        runBlocking { rewrites.owe(INDEX, listOf("state.name")) }
        time += 10.seconds
        look()
        rewrites.owes(INDEX).assert().isTrue()
        time += 10.seconds
        look()

        rewrites.owes(INDEX).assert().isFalse()
        started.size.assert().isEqualTo(1)
    }

    @Test
    fun `a rewrite that does not start is owed, and starts at a look after a back-off that doubles`() {
        startFails = 2
        answers += status()
        runBlocking { rewrites.owe(INDEX, listOf("state.name")) }
        rewrites.owes(INDEX).assert().isTrue()
        time += 10.seconds
        look()
        // The second failure doubles the back-off: not due at 10 s, due at 20 s.
        time += 10.seconds
        look()
        started.size.assert().isEqualTo(0)
        time += 10.seconds
        look()
        started.size.assert().isEqualTo(1)
        time += 10.seconds
        look()
        rewrites.owes(INDEX).assert().isFalse()
    }

    @Test
    fun `while one query looks at the task, another does not`(): Unit = runBlocking {
        val held = CompletableFuture<GetTasksResponse>()
        answers += { held }
        rewrites.owe(INDEX, listOf("state.name"))
        time += 10.seconds
        val first = async { rewrites.follow(INDEX) }
        yield()
        rewrites.follow(INDEX)
        reads.get().assert().isEqualTo(1)
        held.complete(status()().get())
        first.await()
        rewrites.owes(INDEX).assert().isFalse()
    }

    @Test
    fun `an index that owes nothing is not read`() {
        look()
        reads.get().assert().isEqualTo(0)
    }

    private fun Int.minutes() = (this * 60).seconds

    private companion object {
        const val INDEX = "wow_snapshot__ctx__thing"
    }
}
