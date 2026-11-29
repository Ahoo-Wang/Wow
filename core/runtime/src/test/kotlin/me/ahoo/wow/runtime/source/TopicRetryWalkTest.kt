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

package me.ahoo.wow.runtime.source

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.eventually
import org.junit.jupiter.api.Test

/** What a retry of an aggregate parked on a topic walks over ([me.ahoo.wow.runtime.subscription.ParkedRetryRun]). */
class TopicRetryWalkTest : TopicSubscriptionsFixtures() {
    @Test
    fun `a retry handles a record the topic holds twice once`(): Unit = runBlocking {
        failing = "o-1" to 2
        val subscriptions = start("node-1")
        // Version 2 published twice, as a publisher that retried a send it did not see acknowledged does.
        topics.publish(orderRecord("o-1", 1), orderRecord("o-1", 2), orderRecord("o-1", 2))
        eventually { ledger.parked(BOARD_ID, order("o-1")) != null }
        failing = null

        subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(true)

        handled.versionsOf("o-1").assert().containsExactly(1, 2)
    }

    @Test
    fun `a reactor's retry passes over the records imported from 9_x, and handles those after them`(): Unit =
        runBlocking {
            failing = "o-1" to 1
            val filter = SubscriptionFilter(ORDER.context, setOf(ORDER.name))
            val reactor = Subscription(BOARD, filter, kind = FunctionKind.REACT) {
                val failure = failing
                if (failure != null && it.ref.id == failure.first && it.version >= failure.second) {
                    throw IllegalStateException("${it.ref}@${it.version} fails")
                }
                handled.record(it)
            }
            val subscriptions = start("node-1", reactor)
            val imported = orderRecord("o-1", 2).copyWith(imported = true)
            topics.publish(orderRecord("o-1", 1), imported, orderRecord("o-1", 3))
            eventually { ledger.parked(BOARD_ID, order("o-1")) != null }
            failing = null

            subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(true)

            // A reactor does not act again on what 9.x already acted on.
            handled.versionsOf("o-1").assert().containsExactly(1, 3)
        }
}
