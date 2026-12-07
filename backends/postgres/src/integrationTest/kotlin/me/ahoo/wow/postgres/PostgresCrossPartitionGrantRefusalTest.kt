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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.SQLException

/**
 * #8088 on PostgreSQL across partitions, for a store's account that lacks a grant: a group across partitions, bound
 * as a values list or as arrays, refuses the type whose table the account may not insert into, and the others commit
 * in each partition. After a definite abort, appended a partition at a time, a type is refused for a lacking grant
 * or a table that still does not exist only while no partition's statement of the chunk ran. Once one ran, it may
 * have committed streams of any type: a `42501` leaves the chunk unknown, and a `42P01` makes the tables sure of
 * again and sends again, with the re-check of each type as before, a stream sent again then refused for a privilege
 * left unknown. A stream appended alone after its partition's own statement aborted, refused for a privilege, refuses
 * its type in that partition only: a stream of the type an earlier partition committed stays committed.
 *
 * The groups of one partition are [PostgresTypeGrantRefusalTest]'s; the account each test acts as is
 * [PostgresGrantRefusalFixture]'s.
 */
class PostgresCrossPartitionGrantRefusalTest : PostgresGrantRefusalFixture() {
    @Test
    fun `a type without INSERT in a group across partitions is refused alone and the others commit in both`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE"), TWO_PARTITIONS) { account ->
            runBlocking {
                // Three streams, within arraysAbove: the statement across partitions with a values list.
                val kinds = mutableListOf<String>()
                val log = account.open(Ddl.VALIDATE, recording(account.dataSource, kinds))

                assertAcrossRefused(account, log, kinds, ACROSS)
            }
        }

    @Test
    fun `a type without INSERT in a group across partitions bound as arrays is refused alone, the others commit`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE"), TWO_PARTITIONS) { account ->
            runBlocking {
                // arraysAbove 0: every group across partitions binds as arrays.
                val kinds = mutableListOf<String>()
                val log = account.open(Ddl.VALIDATE, recording(account.dataSource, kinds), arraysAbove = 0)

                assertAcrossRefused(account, log, kinds, ARRAYS)
            }
        }

    @Test
    fun `INSERT revoked once a definite abort's partition committed a stream of the type leaves the chunk unknown`() =
        withAccount(mapOf(ORDER to ALL, REFUND to ALL), TWO_PARTITIONS) { account ->
            runBlocking {
                // A NUL fails the statement across partitions at bind, a definite abort: each partition is then a
                // group of its own. The first partition's statement aborts on the NUL too, and its streams are
                // appended one by one, refund's committing; INSERT on refund is revoked as the second partition's
                // statement is prepared, which PostgreSQL then refuses for a privilege, after refund's r committed.
                val kinds = mutableListOf<String>()
                var groups = 0
                val revoking = recording(account.dataSource, kinds) { kind ->
                    if (kind == GROUP && ++groups == 2) {
                        account.admin("REVOKE INSERT ON TABLE ${account.schema}.${logOf(REFUND)} FROM ${account.role}")
                    }
                }
                val log = account.open(Ddl.VALIDATE, revoking)
                val group = listOf(
                    stream(refIn(refund, 0, "r"), 1),
                    withNul(stream(refIn(order, 0, "n"), 1)),
                    stream(refIn(refund, 1, "s"), 1),
                    stream(refIn(order, 1, "b"), 1),
                )

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes.map { it.javaClass.simpleName }.assert().describedAs("statements $kinds")
                    .isEqualTo(List(group.size) { "Unknown" })
                kinds.assert().isEqualTo(listOf(ACROSS, GROUP, ALONE, ALONE, GROUP))
                log.read(group[0].ref).toList().single().version.assert().isEqualTo(1)
                account.rows(REFUND).assert().isEqualTo(1)
                account.rows(ORDER).assert().isEqualTo(0)
            }
        }

    @Test
    fun `INSERT revoked at a later partition's stream alone refuses the type there, an earlier partition's stands`() =
        withAccount(mapOf(ORDER to ALL, REFUND to ALL), TWO_PARTITIONS) { account ->
            runBlocking {
                // A NUL in the second partition fails the statement across partitions at bind, a definite abort. The
                // first partition's statement commits refund's r; the second's aborts on the NUL too, and its streams
                // are appended one by one. INSERT on refund is revoked as x's statement alone is prepared, which
                // PostgreSQL refuses for a privilege: refund is refused in that partition, x and y, another aggregate
                // so that only the type answers it, with no statement of its own. r, committed, stays so.
                val kinds = mutableListOf<String>()
                var alone = 0
                val revoking = recording(account.dataSource, kinds) { kind ->
                    if (kind == ALONE && ++alone == 2) {
                        account.admin("REVOKE INSERT ON TABLE ${account.schema}.${logOf(REFUND)} FROM ${account.role}")
                    }
                }
                val log = account.open(Ddl.VALIDATE, revoking)
                val group = listOf(
                    stream(refIn(refund, 0, "r"), 1),
                    withNul(stream(refIn(order, 1, "n"), 1)),
                    stream(refIn(refund, 1, "x"), 1),
                    stream(refIn(refund, 1, "y"), 1),
                    stream(refIn(order, 1, "b"), 1),
                )

                val outcomes = log.appendAll(group.map { Append.of(it) })

                val sent = kinds.toList()
                outcomes.map { it.javaClass.simpleName }.assert().describedAs("statements $sent")
                    .isEqualTo(listOf("Committed", "Rejected", "Unwritable", "Unwritable", "Committed"))
                sent.assert().isEqualTo(listOf(ACROSS, GROUP, GROUP, ALONE, ALONE, GRANTS, ALONE))
                listOf(0 to 0, 4 to 1).forEach { (at, partition) ->
                    (outcomes[at] as AppendOutcome.Committed).position.partition.assert().isEqualTo(partition)
                    log.read(group[at].ref).toList().single().version.assert().isEqualTo(1)
                }
                val refused = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }
                refused.message.assert().isEqualTo(lacking(REFUND))
                outcomes[2].assertRefusedAs(refused)
                outcomes[3].assertRefusedAs(refused)
                account.rows(REFUND).assert().isEqualTo(1)
                account.rows(ORDER).assert().isEqualTo(1)
            }
        }

    @Test
    fun `a type without INSERT met after a definite abort's earlier partition committed leaves the chunk unknown`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE"), TWO_PARTITIONS) { account ->
            runBlocking {
                // As above with no race: refund lacks INSERT from the start, and only the second partition holds it.
                // The first partition's streams appended one by one commit order's a before the second partition's
                // statement is refused for a privilege.
                val kinds = mutableListOf<String>()
                val log = account.open(Ddl.VALIDATE, recording(account.dataSource, kinds))
                val group = listOf(
                    stream(refIn(order, 0, "a"), 1),
                    withNul(stream(refIn(order, 0, "n"), 1)),
                    stream(refIn(refund, 1, "x"), 1),
                    stream(refIn(order, 1, "b"), 1),
                )

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes.map { it.javaClass.simpleName }.assert().describedAs("statements $kinds")
                    .isEqualTo(List(group.size) { "Unknown" })
                kinds.assert().isEqualTo(listOf(ACROSS, GROUP, ALONE, ALONE, GROUP))
                log.read(group[0].ref).toList().single().version.assert().isEqualTo(1)
                account.rows(ORDER).assert().isEqualTo(1)
                account.rows(REFUND).assert().isEqualTo(0)
            }
        }

    @Test
    fun `a type without INSERT in the first partition after a definite abort is refused, the others commit`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE"), TWO_PARTITIONS) { account ->
            runBlocking {
                // A NUL in the second partition fails the statement across partitions at bind, a definite abort. The
                // first partition's statement, holding refund, is then refused for a privilege before any partition's
                // ran: nothing of the chunk committed, so refund is refused and the others are sent again, where
                // each commits afresh (none AlreadyCommitted), the NUL's stream appended alone and rejected.
                val kinds = mutableListOf<String>()
                val log = account.open(Ddl.VALIDATE, recording(account.dataSource, kinds))
                val group = listOf(
                    stream(refIn(refund, 0, "x"), 1),
                    stream(refIn(order, 0, "a"), 1),
                    withNul(stream(refIn(order, 1, "n"), 1)),
                    stream(refIn(order, 1, "b"), 1),
                )

                val outcomes = log.appendAll(group.map { Append.of(it) })

                val sent = kinds.toList()
                outcomes.map { it.javaClass.simpleName }.assert().describedAs("statements $sent")
                    .isEqualTo(listOf("Unwritable", "Committed", "Rejected", "Committed"))
                sent.assert().isEqualTo(
                    listOf(ACROSS, GROUP, GRANTS, GRANTS, ACROSS, GROUP, GROUP, ALONE, ALONE)
                )
                listOf(1 to 0, 3 to 1).forEach { (at, partition) ->
                    (outcomes[at] as AppendOutcome.Committed).position.partition.assert().isEqualTo(partition)
                    log.read(group[at].ref).toList().single().version.assert().isEqualTo(1)
                }
                val alone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }
                alone.message.assert().isEqualTo(lacking(REFUND))
                outcomes[0].assertRefusedAs(alone)
                account.rows(REFUND).assert().isEqualTo(0)
                account.rows(ORDER).assert().isEqualTo(2)
            }
        }

    @Test
    fun `a table dropped once a definite abort's partition committed leaves the chunk unknown under ddl none`() =
        withAccount(mapOf(ORDER to ALL, REFUND to ALL), TWO_PARTITIONS) { account ->
            runBlocking {
                // As the revoke above, with refund's table dropped as the second partition's statement is prepared:
                // it fails with 42P01 after refund's r committed. The tables are made sure of again once, refusing
                // none, and the chunk sent again meets no table too.
                val kinds = mutableListOf<String>()
                var groups = 0
                val dropping = recording(account.dataSource, kinds) { kind ->
                    if (kind == GROUP && ++groups == 2) {
                        account.admin("DROP TABLE ${account.schema}.${logOf(REFUND)}")
                    }
                }
                val log = account.open(Ddl.NONE, dropping)
                val group = listOf(
                    stream(refIn(refund, 0, "r"), 1),
                    withNul(stream(refIn(order, 0, "n"), 1)),
                    stream(refIn(refund, 1, "s"), 1),
                    stream(refIn(order, 1, "b"), 1),
                )

                val outcomes = log.appendAll(group.map { Append.of(it) })

                val sent = kinds.toList()
                outcomes.map { it.javaClass.simpleName }.assert().describedAs("statements $sent")
                    .isEqualTo(List(group.size) { "Unknown" })
                outcomes.forEach { it.deniedState().assert().isEqualTo(UNDEFINED_TABLE) }
                sent.assert().isEqualTo(listOf(ACROSS, GROUP, ALONE, ALONE, GROUP, ACROSS))
                account.exists(REFUND).assert().isFalse()
                account.rows(ORDER).assert().isEqualTo(0)
            }
        }

    @Test
    fun `a grant the re-check lacks once a definite abort's partition committed leaves the chunk unknown`() =
        withAccount(mapOf(ORDER to ALL, REFUND to ALL), TWO_PARTITIONS) { account ->
            runBlocking {
                // As the drop above under ddl auto: order's table is dropped as the second partition's statement is
                // prepared, which fails with 42P01 after refund's r committed, and SELECT on the format table is
                // revoked with it. Making refund's table sure of again reads its format record, which PostgreSQL
                // refuses for a privilege: thrown, not read as a refusal of refund, whose r committed.
                val kinds = mutableListOf<String>()
                var groups = 0
                val dropping = recording(account.dataSource, kinds) { kind ->
                    if (kind == GROUP && ++groups == 2) {
                        account.admin("DROP TABLE ${account.schema}.${logOf(ORDER)}")
                        val format = "${account.schema}.${PostgresFormat.TABLE}"
                        account.admin("REVOKE SELECT ON TABLE $format FROM ${account.role}")
                    }
                }
                val log = account.open(Ddl.AUTO, dropping)
                val group = listOf(
                    stream(refIn(refund, 0, "r"), 1),
                    withNul(stream(refIn(order, 0, "n"), 1)),
                    stream(refIn(refund, 1, "s"), 1),
                    stream(refIn(order, 1, "b"), 1),
                )

                val outcomes = log.appendAll(group.map { Append.of(it) })

                val sent = kinds.toList()
                outcomes.map { it.javaClass.simpleName }.assert().describedAs("statements $sent")
                    .isEqualTo(List(group.size) { "Unknown" })
                outcomes.forEach { outcome ->
                    val denied = causesOf((outcome as AppendOutcome.Unknown).cause).filterIsInstance<SQLException>()
                        .first()
                    denied.sqlState.assert().isEqualTo(INSUFFICIENT_PRIVILEGE)
                    denied.message.assert().contains(PostgresFormat.TABLE)
                }
                sent.assert().isEqualTo(listOf(ACROSS, GROUP, ALONE, ALONE, GROUP))
                account.rows(REFUND).assert().isEqualTo(1)
                account.exists(ORDER).assert().isFalse()
            }
        }

    @Test
    fun `INSERT revoked from a stream sent again alone after a table dropped once a partition ran leaves it unknown`() =
        withAccount(mapOf(ORDER to ALL, REFUND to ALL), TWO_PARTITIONS) { account ->
            runBlocking {
                // Refund's m holds a NUL, so each statement holding it aborts at bind, a definite abort. The first
                // round's statement across partitions aborts, then the first partition's, whose streams appended one
                // by one commit refund's r; order's table is dropped as the second partition's statement is prepared,
                // which fails with 42P01 after r committed. Under ddl validate the re-check refuses order, and refund's
                // streams are sent again: the first partition's statement aborts on m again, and INSERT on refund is
                // revoked as r's statement alone is prepared, which PostgreSQL refuses for a privilege. r may be the
                // stream the first round committed: it is unknown, not refused (refund's table holds it).
                val kinds = mutableListOf<String>()
                var alone = 0
                var groups = 0
                val racing = recording(account.dataSource, kinds) { kind ->
                    if (kind == GROUP && ++groups == 2) account.admin("DROP TABLE ${account.schema}.${logOf(ORDER)}")
                    if (kind == ALONE && ++alone == 3) {
                        account.admin("REVOKE INSERT ON TABLE ${account.schema}.${logOf(REFUND)} FROM ${account.role}")
                    }
                }
                val log = account.open(Ddl.VALIDATE, racing)
                val group = listOf(
                    stream(refIn(refund, 0, "r"), 1),
                    withNul(stream(refIn(refund, 0, "m"), 1)),
                    stream(refIn(order, 1, "b"), 1),
                )

                val outcomes = log.appendAll(group.map { Append.of(it) })

                val sent = kinds.toList()
                outcomes.map { it.javaClass.simpleName }.assert().describedAs("statements $sent")
                    .isEqualTo(listOf("Unknown", "Rejected", "Unwritable"))
                outcomes[0].deniedState().assert().isEqualTo(INSUFFICIENT_PRIVILEGE)
                (outcomes[2] as AppendOutcome.Unwritable).cause.assert().isInstanceOf(IllegalStateException::class.java)
                sent.assert().isEqualTo(listOf(ACROSS, GROUP, ALONE, ALONE, GROUP, GROUP, ALONE, ALONE))
                log.read(group[0].ref).toList().single().version.assert().isEqualTo(1)
                account.rows(REFUND).assert().isEqualTo(1)
                account.exists(ORDER).assert().isFalse()
            }
        }

    /**
     * Appends a group of order's streams, one in each of two partitions, and refund's, whose table [account] may not
     * insert into, through [log], whose statements [kinds] records: the group is sent as [statement], refused for a
     * privilege, and sent again without refund, whose stream is refused as an append of it alone throws.
     */
    private suspend fun assertAcrossRefused(
        account: Account,
        log: PostgresEventLog,
        kinds: List<String>,
        statement: String,
    ) {
        val group = listOf(
            stream(refIn(order, 0, "a"), 1),
            stream(refIn(refund, 1, "x"), 1),
            stream(refIn(order, 1, "b"), 1),
        )

        val outcomes = log.appendAll(group.map { Append.of(it) })

        val sent = kinds.toList()
        outcomes.map { it.javaClass.simpleName }.assert().describedAs("statements $sent")
            .isEqualTo(listOf("Committed", "Unwritable", "Committed"))
        sent.assert().isEqualTo(listOf(statement, GRANTS, GRANTS, statement))
        listOf(0 to 0, 2 to 1).forEach { (at, partition) ->
            (outcomes[at] as AppendOutcome.Committed).position.partition.assert().isEqualTo(partition)
            log.read(group[at].ref).toList().single().version.assert().isEqualTo(1)
        }
        val alone = assertThrows<IllegalStateException> {
            runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
        }
        alone.message.assert().isEqualTo(lacking(REFUND))
        outcomes[1].assertRefusedAs(alone)
        account.rows(REFUND).assert().isEqualTo(0)
    }

    /** The ref of [type] whose id, [prefix] and a number, the log places in [partition] of [TWO_PARTITIONS]. */
    private fun refIn(type: AggregateType, partition: Int, prefix: String): AggregateRef =
        generateSequence(0) { it + 1 }.map { type.ref("t", "$prefix$it") }
            .first { Partitioner.partitionOf(it, TWO_PARTITIONS) == partition }

    /** [stream] with a NUL in its command type, which PostgreSQL refuses when the statement's parameters bind. */
    private fun withNul(stream: EventStreamRecord) = stream.copyWith(commandType = stream.commandType + "\u0000")

    private companion object {
        const val UNDEFINED_TABLE = "42P01"
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val TWO_PARTITIONS = 2
    }
}
