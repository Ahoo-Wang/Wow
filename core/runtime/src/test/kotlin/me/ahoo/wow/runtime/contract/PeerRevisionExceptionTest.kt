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

package me.ahoo.wow.runtime.contract

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/**
 * What the node's log says of a peer's event at a revision its contract does not declare (#7604), by direction: a
 * newer one is read once the consumer takes the producer's contract and the entry is retried; an older one no later
 * contract reads, so the operator skips the entry or reads the event with a handler of the whole stream.
 */
class PeerRevisionExceptionTest {
    class Shipped

    @Test
    fun `a newer revision should say to take the producer's contract, then retry`() {
        val newer = PeerRevisionException("sales.order.Shipped", 2, 1, Shipped::class.java)
        newer.newer.assert().isTrue()
        newer.message.assert().isEqualTo(
            "sales.order.Shipped is at revision 2, and the contract on the class path declares revision 1, which " +
                "${Shipped::class.java.name} is: a handler of it cannot read the event. Take the producer's contract " +
                "of revision 2, then retry what parked.",
        )
    }

    @Test
    fun `an older revision should say that a retry does not help, and what an operator can do`() {
        val older = PeerRevisionException("sales.order.Shipped", 1, 2, Shipped::class.java)
        older.newer.assert().isFalse()
        older.message.assert().isEqualTo(
            "sales.order.Shipped is at revision 1, and the contract on the class path declares revision 2, which " +
                "${Shipped::class.java.name} is: a handler of it cannot read the event. No later contract reads an " +
                "earlier revision, so a retry does not help: skip the entry to go on without it, or read the event " +
                "with a handler of the whole stream, which takes every revision; nothing publishes the history again " +
                "at revision 2.",
        )
    }
}
