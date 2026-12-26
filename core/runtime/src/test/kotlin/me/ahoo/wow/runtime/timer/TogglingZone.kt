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

package me.ahoo.wow.runtime.timer

import java.time.ZoneOffset
import java.time.zone.ZoneRules
import java.time.zone.ZoneRulesException
import java.time.zone.ZoneRulesProvider
import java.util.NavigableMap
import java.util.TreeMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * A region whose rules this JVM knows only while [known]: a node's time-zone data, before and after an update (#7537).
 * Registered for the test JVM's life (a provider cannot be unregistered): a test that reads the rules of every
 * available zone would meet it, failing or running out of memory as [known] and [fatalReads] say.
 */
internal object TogglingZone : ZoneRulesProvider() {
    @Suppress("MayBeConst") // Not inlined: reading it initializes the object, which registers the provider.
    val ID = "Wow/Test-7537"

    @Volatile
    var known = false

    /** How many of the next reads of the rules run out of memory, a fatal error; the reads after them go by [known]. */
    val fatalReads = AtomicInteger()

    /** What the next reads of the rules throw, one a read; the reads after them go by [fatalReads] and [known]. */
    val failures = ConcurrentLinkedQueue<Throwable>()

    init {
        registerProvider(this)
    }

    override fun provideZoneIds(): Set<String> = setOf(ID)

    override fun provideRules(zoneId: String, forCaching: Boolean): ZoneRules {
        failures.poll()?.let { throw it }
        if (fatalReads.getAndUpdate { maxOf(it - 1, 0) } > 0) {
            throw OutOfMemoryError("Reading the rules of $zoneId ran out of memory.")
        }
        if (!known) {
            throw ZoneRulesException("The rules of $zoneId are not on this node.")
        }
        return ZoneOffset.UTC.rules
    }

    override fun provideVersions(zoneId: String): NavigableMap<String, ZoneRules> = TreeMap()
}
