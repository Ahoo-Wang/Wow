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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.Test

/**
 * #7310: a node's gateway refuses every command until the node starts (`wow.node.starting`, which a caller takes to
 * another node, as a closing node's refusal), its start not having decided whether it is on standby nor acquired a
 * lease; the start decides which it is.
 */
class UnstartedNodeTest : ServiceNodeFixtures() {
    @Test
    fun `a node that has not started refuses a command as starting, and admits it once started`(): Unit = runBlocking {
        val node = node("node-1")
        node.state.assert().isEqualTo(ServiceNode.State.NEW)

        node.gateway.execute(deposit(id = "a-1")).let {
            it.status.assert().isEqualTo(CommandResult.Status.FAILED)
            it.error!!.code.assert().isEqualTo(FrameworkCodes.NODE_STARTING)
            it.error!!.message.assert().contains("has not started")
        }
        node.standby.assert().isFalse()

        node.start()
        node.gateway.execute(deposit(id = "a-1")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `a node started on standby refuses as on standby until activated`(): Unit = runBlocking {
        val node = node("node-1")
        node.start(standby = true)

        node.gateway.execute(deposit(id = "a-1")).error!!.message.assert().contains("on standby until the cut-over")
        node.activate("operator", "cut-over")
        node.gateway.execute(deposit(id = "a-1")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }
}
