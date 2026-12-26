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

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** [HostFatals]: what the parts built before the node report reaches the node's fatal errors, as their own part's. */
class HostFatalsTest {
    private val hostFatals = HostFatals()
    private val nodeFatals = NodeFatals("node-1")

    /** A coroutine of a scope with [context] that fails with [failure], run to its end on this thread. */
    private fun fail(context: CoroutineContext, failure: Throwable) {
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + context).launch { throw failure }
    }

    @Test
    fun `a fatal error once the node is built is recorded as the part's`() {
        hostFatals.bind(nodeFatals)
        fail(hostFatals.contextOf(Component.NODE, "signals"), OutOfMemoryError("late"))
        val first = nodeFatals.first!!
        first.component.assert().isEqualTo(Component.NODE)
        first.name.assert().isEqualTo("signals")
    }

    @Test
    fun `a fatal error before the node is built is handed to it once, when it is`() {
        fail(hostFatals.contextOf(Component.NODE, "peer-discovery"), OutOfMemoryError("early"))
        nodeFatals.isFatal.assert().isFalse()
        hostFatals.bind(nodeFatals)
        nodeFatals.first!!.name.assert().isEqualTo("peer-discovery")

        val another = NodeFatals("node-2")
        hostFatals.bind(another)
        another.isFatal.assert().isFalse()
    }

    @Test
    fun `the part named is not shadowed by the one the failed coroutine ran as`() {
        val other = NodeFatals("node-2")
        hostFatals.bind(nodeFatals)
        fail(
            other.contextOf(Component.OWNERSHIP, "group") + hostFatals.contextOf(Component.NODE, "signals"),
            OutOfMemoryError("nested"),
        )
        nodeFatals.first!!.component.assert().isEqualTo(Component.NODE)
        nodeFatals.first!!.name.assert().isEqualTo("signals")
        other.isFatal.assert().isFalse()
    }

    @Test
    fun `the node of the context is taken as it is built, and every bean passes as it is`() {
        val node = mockk<ServiceNode> { every { fatals } returns nodeFatals }
        val another = Any()
        hostFatals.postProcessAfterInitialization(another, "another").assert().isSameAs(another)
        hostFatals.postProcessAfterInitialization(node, "wowServiceNode").assert().isSameAs(node)
        fail(hostFatals.contextOf(Component.NODE, "signals"), OutOfMemoryError("bound"))
        nodeFatals.isFatal.assert().isTrue()
    }

    @Test
    fun `a fatal error of a block is handed to the coroutine's handler and thrown on, another is only thrown`() {
        val handled = mutableListOf<Throwable>()
        val scope = CoroutineScope(CoroutineExceptionHandler { _, failure -> handled += failure })
        val fatal = OutOfMemoryError("block")
        assertThrows<OutOfMemoryError> { scope.reportingFatals { throw fatal } }
        handled.assert().containsExactly(fatal)
        assertThrows<IllegalStateException> { scope.reportingFatals { error("plain") } }
        handled.assert().containsExactly(fatal)
        // Without a handler it is thrown on all the same.
        assertThrows<OutOfMemoryError> { CoroutineScope(EmptyCoroutineContext).reportingFatals { throw fatal } }
        scope.reportingFatals { 1 }.assert().isEqualTo(1)
    }
}
