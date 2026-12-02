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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.spring.boot.node.VaultFragments.Companion.FRAGMENT
import me.ahoo.wow.spring.boot.node.VaultFragments.Companion.LOCKER
import me.ahoo.wow.spring.boot.node.VaultFragments.Companion.RENTED
import me.ahoo.wow.spring.boot.node.VaultFragments.Companion.SENSITIVE
import me.ahoo.wow.spring.boot.transport.InMemoryTopicsAutoConfiguration
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * A host's start refuses an own fragment whose state or event the read side refuses (#7725), whether it serves reads
 * or publishes the stream: before, a host serving reads started and failed the payload's first read, and one
 * publishing the stream failed where it assembled its sinks, so whether it started depended on whether the stream was
 * published. Now both refuse at the start with one line naming the fragment, the payload and the place. A fragment
 * the read side accepts starts either way.
 *
 * The host serves the bank's context and the vault's module, whose fragment holds the row's shape ([VaultFragments]),
 * as a fragment the build did not write would.
 */
class HostReadSideStartTest {
    @TempDir
    lateinit var classPath: File

    private val vault by lazy { VaultFragments(classPath) }
    private val unread = mapOf("cards" to mapOf("type" to "object", "patternProperties" to mapOf("^.+$" to SENSITIVE)))

    @TestFactory
    fun `a fragment whose state the read side refuses fails the start, read or published`(): List<DynamicTest> =
        Running.entries.map { running ->
            DynamicTest.dynamicTest(running.name) {
                val failure = vault.rootCause(vault.loader(locker = unread, publishes = running.publishes), running)
                failure.assert().contains(
                    "fragment $FRAGMENT: the read side refuses the state of vault.locker, #/\$defs/$LOCKER: Masked " +
                        "query schema holds a @Sensitive value below patternProperties at [state.cards], which no " +
                        "read walks;",
                )
                // Said once: the host's own compile of the payload, which would refuse it too, does not run after it.
                failure.split("the state of vault.locker").size.assert().isEqualTo(2)
            }
        }

    @TestFactory
    fun `a fragment whose event alone the read side refuses fails the start, read or published`(): List<DynamicTest> =
        Running.entries.map { running ->
            DynamicTest.dynamicTest(running.name) {
                val failure = vault.failure(vault.loader(rented = unread, publishes = running.publishes), running)
                failure.assert().contains(
                    "fragment $FRAGMENT: the read side refuses the body of event LockerRented of vault.locker, " +
                        "#/\$defs/$RENTED: Masked query schema holds a @Sensitive value below patternProperties at " +
                        "[state.cards], which no read walks;",
                ).doesNotContain("the state of vault.locker")
            }
        }

    @TestFactory
    fun `a fragment whose state the read side accepts starts, read or published`(): List<DynamicTest> =
        Running.entries.map { running ->
            DynamicTest.dynamicTest(running.name) {
                val cards = mapOf("cards" to mapOf("type" to "object", "additionalProperties" to SENSITIVE))
                vault.start(vault.loader(locker = cards, publishes = running.publishes), running).use { host ->
                    host.node.contexts.keys.assert().contains("vault")
                    // The sinks are assembled, the published locker's state mask compiled with them.
                    host.context.getBean(InMemoryTopicsAutoConfiguration.IN_MEMORY_SINKS, PublishedSinks::class.java)
                        .assert().isNotNull()
                }
            }
        }
}
