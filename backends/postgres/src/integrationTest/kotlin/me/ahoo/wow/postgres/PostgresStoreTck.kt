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

package me.ahoo.wow.postgres

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.ledger.PostgresFailureLedger
import me.ahoo.wow.postgres.reservation.PostgresReservationTables
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.postgres.subscription.PostgresCheckpointStore
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.postgres.timer.PostgresTimerTables
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StorePool
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.tck.LaterFormat
import me.ahoo.wow.tck.StorePort
import me.ahoo.wow.tck.StoreTck

/** The whole PostgreSQL store, opened through its provider as the host opens it, against every port's contract. */
class PostgresStoreTck : StoreTck() {
    override fun config(): StoreConfig = StoreConfig.of(
        name = "tck",
        type = PostgresStoreProvider.TYPE,
        resources = StoreResources.of(mapOf("dataSource" to PostgresFixture.dataSource)),
    )

    /** It serves queries, says its pool, and records its logs' types. */
    override val facets: List<Class<*>> = listOf(StoreQueries::class.java, StorePool::class.java, HeldLogs::class.java)

    /** PostgreSQL's jsonb refuses a NUL character. */
    override fun refused(stream: EventStreamRecord): EventStreamRecord =
        stream.withEvents(listOf(EventRecord.of("x.aggregate.Named", 1, """{"name":"a\u0000b"}""")))

    /**
     * The table's record in `wow_format`. A partition's head and frontier are its counter's, in a table of the
     * context's own, so they read no log table.
     */
    override fun laterFormat(port: StorePort, type: AggregateType): LaterFormat {
        val structure = when (port) {
            StorePort.LOG -> PostgresEventLogTables(type.context).aggregate(type.name).base
            StorePort.SNAPSHOTS -> PostgresIdentifiers.of(PostgresSnapshotTables.PREFIX, type.context, type.name)
            StorePort.TIMERS -> PostgresTimerTables(type.context).aggregate(type.name).base
            StorePort.CHECKPOINTS -> PostgresCheckpointStore.TABLE
            StorePort.LEASES -> PostgresLeaseStore.LEASES
            StorePort.LEDGER -> PostgresFailureLedger.DEFAULT_TABLE
            StorePort.RESERVATIONS -> PostgresReservationTables(type.context, type.name).name
        }
        PostgresFixture.bumpFormat(structure)
        return LaterFormat.of(structure, positionsApart = port == StorePort.LOG) {
            PostgresFixture.bumpFormat(structure, by = -1)
        }
    }
}
