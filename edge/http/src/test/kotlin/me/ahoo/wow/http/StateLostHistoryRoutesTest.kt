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

package me.ahoo.wow.http

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.EventCodec
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType

/**
 * Commands and state routes over a log that lost a version of an aggregate or stored one twice: every path that needs
 * the broken history answers the same `wow.aggregate.history-incomplete` problem (HTTP 500, retry none) naming the
 * aggregate and the version and never its domain data, and never as an aggregate, version or trace there is not. What
 * needs none of the broken history is read as ever, what was never committed is still not found, and an unexpected
 * storage failure keeps a plain 500 with no framework code.
 */
class StateLostHistoryRoutesTest {
    private val ref = AggregateType(CONTEXT, "cart").ref(TENANT, "c-1")
    private val node = HttpNode().apply { addItems(ref, 3) }

    private fun snapshot(version: Int = 3) = runBlocking {
        val cart = Cart().apply { items = version }
        node.snapshots.save(
            EventCodec().snapshotOf(cartModel, ref, cart, version, Scope("alice"), 1000L, 1000L * version),
        )
    }

    private fun assertHistoryIncomplete(answer: Answer, label: String, expectedDetail: String) {
        answer.status.assert().describedAs(label).isEqualTo(FAILED)
        answer.contentType.assert().describedAs(label).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
        val body = answer.body!!
        body["code"]?.asString().assert().describedAs(label).isEqualTo(HISTORY_INCOMPLETE)
        body["title"]?.asString().assert().describedAs(label).isEqualTo("History incomplete")
        body["retry"]?.asString().assert().describedAs(label).isEqualTo("none")
        answer.headers.getFirst("Retry-After").assert().describedAs(label).isNull()
        val detail = body["detail"]?.asString().orEmpty()
        detail.assert().describedAs(label).contains(expectedDetail).doesNotContain("apple")
        body.toString().assert().describedAs(label).doesNotContain("apple")
    }

    private fun assertAnswers(expectedDetail: String, vararg expected: Pair<String, Int>) = expected.forEach { (path, status) ->
        val answer = node.get("/shop/cart/c-1/state$path")
        answer.status.assert().describedAs(path).isEqualTo(status)
        if (status == FAILED) {
            assertHistoryIncomplete(answer, path, expectedDetail)
        }
    }

    @Test
    fun `without a snapshot, a command and every read of an aggregate whose history lost a version answer the same code`() {
        assertAnswers(MISSING_DETAIL, "" to OK, "?version=2" to OK, "?at=$SECOND_COMMIT" to OK, "/trace" to OK)
        node.lost = 2
        assertHistoryIncomplete(
            node.post("/shop/cart/c-1/add-item", """{"sku":"pear","quantity":1}"""),
            "command",
            "$MISSING_DETAIL The command committed nothing.",
        )
        assertAnswers(
            MISSING_DETAIL,
            "" to FAILED,
            "?minVersion=3" to FAILED,
            "?version=3" to FAILED,
            "?version=2" to FAILED,
            "?at=$SECOND_COMMIT" to FAILED,
            "/trace" to FAILED,
        )
        // Without a snapshot, another caller also hits the broken log before access attributes can be loaded.
        assertHistoryIncomplete(node.get("/shop/cart/c-1/state", user = "bob"), "bob latest", MISSING_DETAIL)
        node.get("/shop/cart/c-2/state").status.assert().isEqualTo(NOT_FOUND)
    }

    @Test
    fun `without a snapshot, a command and every read of an aggregate whose history stored a version twice answer the same code`() {
        node.twice = 2
        assertHistoryIncomplete(
            node.post("/shop/cart/c-1/add-item", """{"sku":"pear","quantity":1}"""),
            "command",
            "$DUPLICATE_DETAIL The command committed nothing.",
        )
        assertAnswers(
            DUPLICATE_DETAIL,
            "" to FAILED,
            "?minVersion=3" to FAILED,
            "?version=3" to FAILED,
            "?version=2" to FAILED,
            "?at=$SECOND_COMMIT" to FAILED,
            "/trace" to FAILED,
        )
        node.get("/shop/cart/c-2/state").status.assert().isEqualTo(NOT_FOUND)
    }

    @Test
    fun `with a snapshot past the lost version, only the reads that need that version fail`() {
        snapshot()
        node.lost = 2
        assertAnswers(
            MISSING_DETAIL,
            "" to OK,
            "?minVersion=3" to OK,
            "?version=3" to OK,
            "?version=1" to OK,
            "?version=2" to FAILED,
            "?at=$SECOND_COMMIT" to FAILED,
            "/trace" to FAILED,
            "/trace?from=2&to=2" to FAILED,
            "/trace?to=1" to OK,
            "/trace?from=4" to OK,
            "?version=4" to NOT_FOUND,
        )
        node.get("/shop/cart/c-1/state/trace", user = "bob").status.assert().isEqualTo(NOT_FOUND)
    }

    @Test
    fun `with a snapshot before the lost version, a hidden caller gets 404 while a visible caller gets history-incomplete`() {
        snapshot(version = 1)
        node.lost = 2
        assertAnswers(
            MISSING_DETAIL,
            "" to OK,
            "?minVersion=3" to FAILED,
            "?version=3" to FAILED,
            "?version=2" to FAILED,
            "?version=1" to FAILED,
            "?at=$SECOND_COMMIT" to FAILED,
            "/trace" to FAILED,
            "/trace?to=1" to FAILED,
        )
        listOf(
            "",
            "?minVersion=3",
            "?version=3",
            "?version=2",
            "?version=1",
            "?at=$SECOND_COMMIT",
            "/trace",
            "/trace?to=1",
        ).forEach { path ->
            node.get("/shop/cart/c-1/state$path", user = "bob").status.assert().describedAs("bob $path")
                .isEqualTo(NOT_FOUND)
        }
    }

    @Test
    fun `a missing aggregate loads its snapshot only once`() {
        node.snapshotsLoaded.set(0)
        node.get("/shop/cart/c-missing/state").status.assert().isEqualTo(NOT_FOUND)
        node.snapshotsLoaded.get().assert().isEqualTo(1)
    }

    @Test
    fun `an unexpected storage failure keeps a plain 500 with no framework code`() {
        node.readFailure = IllegalStateException("unexpected storage corruption detail")
        val answer = node.get("/shop/cart/c-1/state")
        answer.status.assert().isEqualTo(FAILED)
        answer.contentType.assert().startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
        answer.body!!["code"].assert().isNull()
        answer.body.toString().assert().doesNotContain("unexpected storage corruption detail")
    }

    private companion object {
        const val HISTORY_INCOMPLETE = FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE
        const val MISSING_DETAIL = "The history of shop.cart/$TENANT/c-1 is incomplete: version 2 is missing."
        const val DUPLICATE_DETAIL = "The history of shop.cart/$TENANT/c-1 is inconsistent: version 2 is stored more than once."
        const val SECOND_COMMIT = "1970-01-01T00:00:02Z"
        const val OK = 200
        const val NOT_FOUND = 404
        const val FAILED = 500
    }
}
