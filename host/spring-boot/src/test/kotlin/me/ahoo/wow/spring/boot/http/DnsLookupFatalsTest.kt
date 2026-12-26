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

package me.ahoo.wow.spring.boot.http

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.naming.NamingException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A fatal error of a DNS lookup, which runs apart from its callers, reaches the handler of the context it runs in. */
class DnsLookupFatalsTest {
    private val handled = CopyOnWriteArrayList<Throwable>()

    private fun targets(lookup: SrvLookup, lookupTimeout: Duration = DnsPeerTargets.LOOKUP_TIMEOUT) = DnsPeerTargets(
        DnsPeerDiscovery.DEFAULT_NAME_TEMPLATE,
        lookup,
        namespace = "default",
        blocking = Dispatchers.IO + CoroutineExceptionHandler { _, failure -> handled += failure },
        lookupTimeout = lookupTimeout,
    )

    @Test
    fun `a fatal error of a lookup its caller awaits reaches the handler and the caller`() {
        targets(SrvLookup { throw OutOfMemoryError("awaited") }).use { targets ->
            assertThrows<OutOfMemoryError> { runBlocking { targets.targetsOf(SERVICE, SERVICE) } }
        }
        handled.single().assert().isInstanceOf(OutOfMemoryError::class.java)
    }

    @Test
    fun `a fatal error of a lookup its caller left reaches the handler, though nothing awaits it`() {
        val release = CountDownLatch(1)
        val lookup = SrvLookup {
            release.await(10, TimeUnit.SECONDS)
            throw OutOfMemoryError("left")
        }
        targets(lookup, lookupTimeout = 50.milliseconds).use { targets ->
            runBlocking {
                targets.targetsOf(SERVICE, SERVICE).assert().isEmpty()
                release.countDown()
                withTimeout(10.seconds) {
                    while (handled.isEmpty()) delay(5)
                }
            }
        }
        handled.single().assert().isInstanceOf(OutOfMemoryError::class.java)
    }

    @Test
    fun `a lookup that fails without a fatal error reaches no handler`() {
        targets(SrvLookup { throw NamingException("refused") }).use { targets ->
            runBlocking { targets.targetsOf(SERVICE, SERVICE).assert().isEmpty() }
        }
        handled.assert().isEmpty()
    }

    private companion object {
        const val SERVICE = "eshop-ordering"
    }
}
