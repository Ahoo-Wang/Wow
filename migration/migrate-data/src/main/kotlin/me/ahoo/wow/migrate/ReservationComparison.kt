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

import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationStore

/**
 * The reservation comparison of `compare`, both ways: every confirmed 9.x key has a confirmed
 * V10 reservation of the same owner, and every key the import confirmed that V10 still holds for that owner is still
 * confirmed to it in 9.x. Counts the keys [compared], those of them that [differ] (missing, pending or another owner's
 * in V10), those of the differing that are [unresolved] (no single owner, so not imported), and the imported keys that
 * are [stale] (released or moved in 9.x). A key whose owner the map excludes ([KeyOwner.Unresolved.excluded]) is not
 * compared, as a person left it out: it is only counted, in [excluded].
 */
internal data class ReservationComparisonResult(
    val name: String,
    val compared: Long,
    val differ: Long,
    val unresolved: Long,
    val stale: Long = 0,
    val excluded: Long = 0,
    val elapsedMillis: Long = 0,
    val total: Long? = null,
    val walked: Long = compared + excluded,
    val done: Boolean = true,
) {
    val passed: Boolean get() = differ == 0L && stale == 0L

    /** Keys walked per second. */
    val keysPerSecond: Double get() = ratePerSecond(walked, elapsedMillis)

    fun render(): String = buildString {
        if (done) {
            append("PrepareKey $name compared: $compared confirmed keys, ${differences()}; ")
            append("$stale imported keys no longer confirmed to their owner in 9.x, ")
            append("${formatRate(keysPerSecond, "keys")} in ${seconds(elapsedMillis)}")
        } else {
            append("PrepareKey $name comparing: $walked keys, $compared confirmed, ${differences()}, ")
            append(formatRate(keysPerSecond, "keys"))
            appendProgressEta(walked, total, keysPerSecond)
        }
    }

    private fun differences(): String = "$differ differ, $unresolved of them without an owner" +
        if (excluded > 0) ", $excluded more whose owner the map excludes" else ""
}

/** Compares the 9.x `PrepareKey`s with the V10 reservations, every key on every run. */
internal class ReservationComparison(
    private val source: NineXEventSource,
    private val reservations: NineXReservationSource,
    private val plan: MigrationPlan,
    private val store: suspend () -> ReservationStore,
    private val pageSize: Int,
    private val imported: ImportedKeys = InMemoryImportedKeys(),
    private val report: (String) -> Unit = {},
    private val running: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    private val batchOps: (suspend () -> ReservationBatchOps)? = null,
) {
    suspend fun compare(name: String): ReservationComparisonResult {
        val reservationPlan = plan.reservations[name]
            ?: throw MigrationException("migration-map.json does not map the 9.x PrepareKey $name.")
        val startedAt = clock()
        val total = blocking { reservations.count(name) }
        val batch = batchOps?.invoke() ?: FallbackReservationBatchOps(store(), DEFAULT_CONCURRENCY)
        var result = ReservationComparisonResult(name, 0, 0, 0, total = total, walked = 0, done = false)
        var after: String? = null
        var walked = 0L
        do {
            val page = blocking { reservations.keys(name, after, pageSize) }
            if (page.isNotEmpty()) {
                result = comparePage(reservationPlan, page, batch, result)
                walked += page.size
                after = page.last().key
                report(result.copy(elapsedMillis = clock() - startedAt, walked = walked, done = false).render())
                stopIfAsked(running) {
                    "the PrepareKey $name compared up to the key $after: its comparison records no position, so the " +
                        "next compare compares it again from the first key"
                }
            }
        } while (page.isNotEmpty())
        var stale = 0L
        // A record repeated within a few pages of itself is counted once, as converge keeps it once (#9851).
        val seen = RecentKeys.ofPages(pageSize)
        val rows = ReservationRows(store())
        imported.forEach(name) { record ->
            stopIfAsked(running) {
                "comparing imported keys of PrepareKey $name before key ${record.key}: its comparison records no " +
                    "position, so the next compare compares it again from the first key"
            }
            if (seen.add(record) &&
                reservationPlan.standing(record, rows, reservations, source) == Standing.STALE
            ) {
                report(
                    "DIFFERS PrepareKey $name/${record.key}: V10 ${record.owner()}, which 9.x no longer confirms it to"
                )
                stale++
            }
        }
        return result.copy(
            stale = stale,
            elapsedMillis = clock() - startedAt,
            walked = walked,
            done = true,
        ).also { report(it.render()) }
    }

    private suspend fun comparePage(
        reservationPlan: ReservationPlan,
        page: List<NineXPreparedKey>,
        batch: ReservationBatchOps,
        result: ReservationComparisonResult,
    ): ReservationComparisonResult {
        val confirmed = page.filter { it.confirmed }
        if (confirmed.isEmpty()) {
            return result
        }
        val owners = blocking { reservationPlan.ownersOf(confirmed, source) }
        var compared = result.compared
        var differ = result.differ
        var unresolved = result.unresolved
        var excluded = result.excluded
        val found = ArrayList<Pair<NineXPreparedKey, KeyOwner.Found>>(confirmed.size)
        confirmed.zip(owners).forEach { (key, owner) ->
            when (owner) {
                is KeyOwner.Found -> found += key to owner
                is KeyOwner.Unresolved -> if (owner.excluded) {
                    excluded++
                } else {
                    report("DIFFERS PrepareKey $key: ${owner.reason}")
                    compared++
                    differ++
                    unresolved++
                }
            }
        }
        if (found.isNotEmpty()) {
            val existing = batch.findAll(
                reservationPlan.aggregate.target,
                found.map { (_, owner) -> ReservationKeyRef(owner.scope, owner.digest) },
            )
            for ((key, owner) in found) {
                val held = existing[ReservationKeyRef(owner.scope, owner.digest)]
                val holder = held?.conf?.owner
                val v10 = when {
                    held == null -> "(none)"
                    holder == null -> "${held.holds.first().owner} pending"
                    holder != owner.owner -> holder.toString()
                    else -> {
                        compared++
                        continue
                    }
                }
                report("DIFFERS PrepareKey $key: 9.x ${owner.owner}, V10 $v10")
                compared++
                differ++
            }
        }
        return result.copy(compared = compared, differ = differ, unresolved = unresolved, excluded = excluded)
    }

    private companion object {
        const val DEFAULT_CONCURRENCY = 8
    }
}
