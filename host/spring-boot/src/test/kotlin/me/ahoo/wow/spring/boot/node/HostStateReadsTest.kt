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

package me.ahoo.wow.spring.boot.node

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.startHost
import me.ahoo.wow.spring.boot.store.HostBackends
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/**
 * The state reads a host builds over the stores it opened ([NodeService.wowStateReads]): which snapshots they prove
 * against the log is what the layout of the stores says.
 */
class HostStateReadsTest {
    @Test
    fun `a snapshot on a store apart from the log is not answered when the log does not prove it`() {
        startHost(
            "wow.stores.main.type" to "memory",
            "wow.stores.side.type" to "memory",
            "wow.log.store" to "main",
            "wow.snapshot.store" to "side",
        ).use { host ->
            host.snapshotsApart().assert().isTrue()
            host.balanceOverLostSnapshot().assert().isEqualTo(DEPOSITED)
        }
    }

    /** One database is restored as a whole, so its snapshots go with its log: the read costs no read of the log. */
    @Test
    fun `a snapshot on the log's own store is answered without reading the log`() {
        startHost().use { host ->
            host.snapshotsApart().assert().isFalse()
            host.balanceOverLostSnapshot().assert().isEqualTo(LOST)
        }
    }

    private fun Host.snapshotsApart(): Boolean = targets().isApart(ACCOUNT)

    private fun Host.targets() =
        checkNotNull(context.getBean(HostBackends::class.java).contexts.getValue(BANK).snapshots)

    /**
     * The balance the host's state reads answer as the latest of an account that holds [DEPOSITED], once its stored
     * snapshot says [LOST] and is of a commit its log does not hold, as after a restore of the log alone.
     */
    private fun Host.balanceOverLostSnapshot(): Long = runBlocking {
        val opened = post("/bank/account/open-account", """{"owner":"alice"}""")
        opened.status.assert().isEqualTo(200)
        val opening = checkNotNull(opened.body)["ref"]
        val ref = ACCOUNT.ref(opening["tenantId"].asString(), opening["id"].asString())
        // Answered once the snapshot is written, the default wait.
        post("/bank/account/${ref.id}/deposit", """{"amount":$DEPOSITED}""").status.assert().isEqualTo(200)

        val snapshots = targets().primaryOf(ACCOUNT)
        val stored = checkNotNull(snapshots.load(ref))
        stored.version.assert().isEqualTo(2)
        val state = WowJson.mapper.readTree(stored.state) as ObjectNode
        state["balance"].asLong().assert().isEqualTo(DEPOSITED)
        val lost = stored.copyWith(
            state = state.put("balance", LOST).toString(),
            lastEventTime = stored.lastEventTime + 1,
            appendId = "lost-history-append",
        )
        snapshots.rebuilds.rewrite(lost, stored.tag).assert().isTrue()

        val latest = checkNotNull(context.getBean(StateReads::class.java).latest(ref))
        latest.version.assert().isEqualTo(2)
        latest.state["balance"].asLong()
    }

    private companion object {
        val ACCOUNT = AggregateType(BANK, "account")
        const val DEPOSITED = 5L
        const val LOST = 999L
    }
}
