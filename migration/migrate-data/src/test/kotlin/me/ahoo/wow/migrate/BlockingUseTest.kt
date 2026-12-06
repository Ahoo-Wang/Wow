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

package me.ahoo.wow.migrate

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.Closeable
import java.io.IOException

/** [blockingUse] closes what it opened as `use` does, whatever its block ends with. */
class BlockingUseTest {
    private class Failing(private val failure: IOException?) : Closeable {
        var closes = 0

        override fun close() {
            closes++
            failure?.let { throw it }
        }
    }

    @Test
    fun `a close that fails after a block that failed is kept beside the block's failure`(): Unit = runTest {
        val resource = Failing(IOException("close"))
        val failure = assertThrows<IllegalStateException> {
            blockingUse({ resource }) { error("block") }
        }
        failure.message.assert().isEqualTo("block")
        failure.suppressed.map { it.message }.assert().containsExactly("close")
        resource.closes.assert().isEqualTo(1)
    }

    @Test
    fun `a close that fails after a block that returned fails the call`(): Unit = runTest {
        val resource = Failing(IOException("close"))
        assertThrows<IOException> { blockingUse({ resource }) { "read" } }.message.assert().isEqualTo("close")
        resource.closes.assert().isEqualTo(1)
    }

    @Test
    fun `nothing opened is nothing to close`(): Unit = runTest {
        blockingUse({ null as Closeable? }) { it }.assert().isNull()
        assertThrows<IllegalStateException> { blockingUse({ null as Closeable? }) { error("block") } }
            .message.assert().isEqualTo("block")
        val resource = Failing(null)
        blockingUse({ resource }) { "read" }.assert().isEqualTo("read")
        resource.closes.assert().isEqualTo(1)
    }
}
