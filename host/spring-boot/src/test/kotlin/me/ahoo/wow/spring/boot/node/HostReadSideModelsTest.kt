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
import me.ahoo.wow.spring.boot.node.VaultFragments.Companion.LOCKER
import me.ahoo.wow.spring.boot.node.VaultFragments.Companion.SENSITIVE
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Where the host assembles its read side, its start compiles what every read of an own payload compiles beyond the
 * fragment's own check (#7725): each payload's masks with the application's mask strategies, and, with its queries
 * on, each own aggregate's snapshot and `events` models, whatever backend serves them. So a payload no read could
 * answer fails the start, naming the aggregate, the payload or the model, and the place, rather than every read of it.
 * A shape the build writes itself is among them: a mask strategy the application did not register.
 */
class HostReadSideModelsTest {
    @TempDir
    lateinit var classPath: File

    private val vault by lazy { VaultFragments(classPath) }

    @TestFactory
    fun `a mask strategy no resolver supplies fails the start, read or published`(): List<DynamicTest> =
        Running.entries.map { running ->
            DynamicTest.dynamicTest(running.name) {
                val owner = SENSITIVE + ("x-wow-mask" to mapOf("strategy" to "unregistered"))
                vault.failure(vault.loader(locker = mapOf("owner" to owner), publishes = running.publishes), running)
                    .assert().contains(
                        "the state of vault.locker, #/\$defs/$LOCKER: Mask strategy [unregistered] is not registered",
                    )
            }
        }

    @Test
    fun `a malformed alias fails the start, naming the snapshot model`() {
        val owner = mapOf("type" to "string", "x-wow-alias" to "holder")
        vault.failure(vault.loader(locker = mapOf("owner" to owner)), Running.READS).assert()
            .contains("the snapshot model of vault.locker: Invalid x-wow-alias on [state.owner]")
    }

    @Test
    fun `a malformed x-wow-index fails the start, naming the snapshot model`() {
        val loader = vault.loader(lockerKeywords = mapOf("x-wow-index" to "owner"))
        vault.failure(loader, Running.READS).assert()
            .contains("the snapshot model of vault.locker: x-wow-index of vault.locker must be an array")
    }

    @Test
    fun `an alias in an event's body fails the start, naming the events model`() {
        // The events model's own field: an alias may not name another field.
        val owner = mapOf("type" to "string", "x-wow-alias" to listOf("aggregateId"))
        vault.failure(vault.loader(rented = mapOf("owner" to owner), queriesEvents = true), Running.READS).assert()
            .contains("the events model of vault.locker: Query field alias [aggregateId] names another field")
    }
}
