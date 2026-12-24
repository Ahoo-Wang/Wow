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

package me.ahoo.wow.tck.snapshot

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.tck.ExactJson
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.util.UUID

/**
 * The fixtures and hooks of the [SnapshotStore] contract ([SnapshotStoreSpec], the class a backend's test extends): the
 * backend's hooks ([createStore], [removeTable], [createGatedStore], [refusedTypeStore], [writeRecordField] with
 * [recordField]), the records a test saves ([snapshot]) and the suite's constants.
 *
 * The contract's cases come in two families, one class each: [SnapshotTableCases], the records of the tables
 * (claims, a table removed under its record, a renewal), then [SnapshotStoreSpec] with the snapshots themselves. They
 * form one chain, because a class has one superclass and JUnit runs the cases a test class inherits; each reads only
 * this class's fixtures and hooks.
 */
@WowSpi
abstract class SnapshotStoreFixtures internal constructor() {
    /** A new, empty snapshot store of bounded context [context]. */
    protected abstract fun createStore(context: String): SnapshotStore

    /** Each test gets its own context, so a backend that keeps snapshots per context isolates the tests. */
    internal val context = "tck_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX)
    internal val type = AggregateType(context, "aggregate")

    internal fun createStore(): SnapshotStore = createStore(context)

    /** The store's rebuild control plane: a store without one skips the tests of it. */
    internal val SnapshotStore.rebuild: SnapshotRebuildStore
        get() = rebuilds.also { assumeTrue(it != null, "The store has no rebuild control plane.") }!!

    protected fun snapshot(
        id: String,
        version: Int,
        tenant: String = "tenant",
        aggregate: AggregateType = type,
        scope: Scope = Scope("owner", "space"),
        deleted: Boolean = false,
        access: Map<String, Any?> = mapOf(
            "region" to "east",
            "level" to 2L,
            "teams" to listOf("a", "b"),
            "lead" to null
        ),
        operator: Operator? = Operator("bob", tenant),
        firstOperator: Operator? = Operator("alice ü", "home", actedElsewhere = true),
        schedules: Map<String, ScheduleRule> = mapOf(
            "pay-timeout" to ScheduleRule.After(1_800_000),
            "report" to ScheduleRule.Cron("0 0 9 * * *", "Asia/Shanghai", Misfire.CATCH_UP),
            "remind" to ScheduleRule.At(FIRST_EVENT_TIME + 60_000),
        ),
    ) = SnapshotRecord(
        ref = aggregate.ref(tenant, id),
        version = version,
        schemaFingerprint = "fingerprint-$version",
        state = """{"id":"$id","version":$version,"text":"ü \" é","items":[{"sku":"a","quantity":2}],"note":null}""",
        scope = scope,
        deleted = deleted,
        firstEventTime = FIRST_EVENT_TIME,
        lastEventTime = FIRST_EVENT_TIME + version,
        access = access,
        operator = operator,
        firstOperator = firstOperator,
        schedules = schedules,
    )

    /**
     * This snapshot as a node writes it that lacks a field of the state's events ([SnapshotRecord.schemaFingerprint]
     * tells which): incomplete, so its stored one is stale from its write on.
     */
    internal fun SnapshotRecord.lacking(): SnapshotRecord =
        copyWith(schemaFingerprint = "$schemaFingerprint without Placed:shop.Placed\$Line.discount")

    internal fun SnapshotRecord?.assertSameAs(expected: SnapshotRecord) {
        this.assert().isNotNull()
        val loaded = checkNotNull(this)
        // A backend may store the state as JSON and give it back reformatted: compare it as JSON.
        ExactJson.of(loaded.state).assert().isEqualTo(ExactJson.of(expected.state))
        loaded.copyWith(state = expected.state).assert().isEqualTo(expected)
    }

    /**
     * Removes [aggregate]'s table, its index, table or collection, under its record, as an operator would; false when
     * the store cannot, which skips the cases that need it. A store whose spec does not override it is not checked for
     * a table removed under its record (`SnapshotRebuildStore`'s contract): its spec says how its structure is removed.
     */
    protected open suspend fun removeTable(aggregate: AggregateType): Boolean = false

    /**
     * A new store of [context], as [createStore] gives, each of whose writes to its tables' records (a claim, a mark, a
     * renewal, a removal's mark) calls [beforeRecordWrite] first and is sent once it returns; null when the spec cannot
     * hold them, which skips the cases that need it. Those cases hold an interleaving of two nodes with it, on the
     * test's side: one node's write waits, between what it read and what it writes, while the other acts.
     */
    protected open fun createGatedStore(context: String, beforeRecordWrite: () -> Unit): SnapshotStore? = null

    /**
     * A snapshot store of [context] whose schema validation accepts [made] and refuses every other aggregate type of
     * [context] (for example, a store under `ddl: validate` where only [made]'s table, collection or index exists);
     * null when the store has no per-type schema refusal, which skips the case of a batch holding a refused type.
     */
    protected open suspend fun refusedTypeStore(context: String, made: String): SnapshotStore? = null

    /**
     * Writes [field], with [value], into [aggregate]'s table record, as a later version of Wow that added the field
     * would; false when the spec cannot, which skips the case that needs it. The store's own version does not know it.
     */
    protected open suspend fun writeRecordField(aggregate: AggregateType, field: String, value: String): Boolean = false

    /** The value of [field] in [aggregate]'s table record, as [writeRecordField] wrote it; null when it is not there. */
    protected open suspend fun recordField(aggregate: AggregateType, field: String): String? = null

    /** [createGatedStore] of this test's context, held by [gate]; a spec that cannot hold its writes skips the case. */
    internal fun gatedStore(gate: RecordWriteGate): SnapshotStore =
        createGatedStore(context, gate::pass).also {
            assumeTrue(it != null, "The store's record writes cannot be held.")
        }!!

    /**
     * Skips the case unless this store renews a table ([SnapshotRebuildStore.renew]), asked of the store itself once
     * [type] is claimed: a renewal at the generation a first claim records answers the record and leaves it as it is,
     * while the SPI's default cannot and answers null. A store that renews is so checked without its spec saying so; one
     * that tells a table removed renews it, or keeps it removed for good.
     */
    internal suspend fun SnapshotStore.assumeRenews() =
        assumeTrue(rebuild.renew(type, 1) != null, "The store does not renew a table.")

    internal companion object {
        private const val CONTEXT_SUFFIX = 12
        private const val FIRST_EVENT_TIME = 1_700_000_000_000L
        const val CONCURRENT_VERSIONS = 32

        /** A field of a table's record that no version of Wow writes, standing for one a later version adds. */
        const val LATER_FIELD = "tck_later"
    }
}
