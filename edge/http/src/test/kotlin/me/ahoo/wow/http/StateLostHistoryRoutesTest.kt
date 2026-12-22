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
import me.ahoo.wow.kernel.EventCodec
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType

/**
 * The state routes over a log that lost a version of an aggregate: a read that needs the lost version fails, a problem
 * of status 500 as an event that cannot be read is, and is never answered as an aggregate, a version or a trace there is
 * not. What needs none of the lost history is read as ever, and what was never committed is still not found.
 */
class StateLostHistoryRoutesTest {
    private val ref = AggregateType(CONTEXT, "cart").ref(TENANT, "c-1")
    private val node = HttpNode().apply { addItems(ref, 3) }

    private fun snapshot() = runBlocking {
        val cart = Cart().apply { items = 3 }
        node.snapshots.save(EventCodec().snapshotOf(cartModel, ref, cart, 3, Scope("alice"), 1000L, 3000L))
    }

    private fun assertAnswers(vararg expected: Pair<String, Int>) = expected.forEach { (path, status) ->
        val answer = node.get("/shop/cart/c-1/state$path")
        answer.status.assert().describedAs(path).isEqualTo(status)
        if (status == FAILED) {
            answer.contentType.assert().describedAs(path).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
            answer.body!!.toString().assert().describedAs(path).doesNotContain("contiguous").doesNotContain("c-1:")
        }
    }

    @Test
    fun `without a snapshot, every read of an aggregate whose history lost a version fails`() {
        assertAnswers("" to OK, "?version=2" to OK, "?at=$SECOND_COMMIT" to OK, "/trace" to OK)
        node.lost = 2
        assertAnswers(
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

    private companion object {
        const val SECOND_COMMIT = "1970-01-01T00:00:02Z"
        const val OK = 200
        const val NOT_FOUND = 404
        const val FAILED = 500
    }
}
