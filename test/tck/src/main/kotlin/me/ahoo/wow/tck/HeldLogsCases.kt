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

package me.ahoo.wow.tck

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.Store
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.util.UUID

/** The cases of [HeldLogs], the facet of a store that says what its logs hold, which [StoreTck] runs on such a store. */
internal object HeldLogsCases {
    private const val LOWER = "tenant-a"
    private const val FIXED = "tenant-b"
    private const val HIGHER = "tenant-c"
    private const val CONTEXT_SUFFIX = 12

    /**
     * [HeldLogs.outside] on [store], and on [another] store over the same storage when it is durable: it answers an
     * aggregate of the type in another tenant, one that sorts before the tenant or after it, and none where no stream of
     * the type is, a voided request and a type of the same name in another context included.
     */
    suspend fun outside(store: Store, another: () -> Store) {
        assumeTrue(store.holdsLogs) { "Skipped: the ${store.type} store holds no log." }
        val held = store.facet(HeldLogs::class.java)
        assumeTrue(held != null) { "Skipped: the ${store.type} store cannot say what its logs hold." }
        val type = AggregateType("tck_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX), "held")
        checkNotNull(held).outside(type, FIXED).assert().describedAs("a type of no log").isNull()

        val log = store.log(type.context, partitions = 1)
        store.createSchemas()
        log.voidRequest(
            type.ref(LOWER, "voided"),
            "request-voided",
            null
        ).assert().isEqualTo(RequestLookup.Voided.of(null))
        held.outside(type, FIXED).assert().describedAs("a voided request alone").isNull()

        val fixed = log.commit(type.ref(FIXED, "fixed-1"))
        held.outside(type, FIXED).assert().describedAs("commits in the tenant alone").isNull()
        held.outside(type, HIGHER).assert().describedAs("a commit in a tenant before it").isEqualTo(fixed)
        held.outside(type, LOWER).assert().describedAs("a commit in a tenant after it").isEqualTo(fixed)

        val higher = log.commit(type.ref(HIGHER, "higher-1"))
        held.outside(type, FIXED).assert().describedAs("a commit in another tenant").isEqualTo(higher)
        held.outside(AggregateType(type.context, "untouched"), FIXED).assert().describedAs("another type").isNull()
        held.outside(AggregateType("${type.context}_b", type.name), FIXED).assert().describedAs("another context")
            .isNull()

        if (store.durable) {
            checkNotNull(another().facet(HeldLogs::class.java)).outside(type, FIXED).assert()
                .describedAs("another store over the storage").isEqualTo(higher)
        }
    }

    /** Commits the first stream of [ref], and answers it. */
    private suspend fun EventLog.commit(ref: AggregateRef): AggregateRef {
        val stream = EventStreamRecord.of(
            ref = ref,
            version = 1,
            commandId = "command-${ref.id}",
            requestId = "request-${ref.id}",
            commandType = "${ref.type}.Act",
            commitTime = 1_700_000_000_000L,
            events = listOf(EventRecord.of("${ref.type}.Happened", 1, "{}")),
            scope = Scope("owner", "space"),
            appendId = "append-${ref.id}",
        )
        append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        return ref
    }
}
