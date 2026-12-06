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

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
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
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * #8088 on PostgreSQL, for a store's account that lacks a grant: a privilege missing while the store makes sure of a
 * type's table (`42501` from the check), or a statement PostgreSQL refused for a privilege (`42501` at the write) on a
 * type whose table the account may not insert into, refuses that type alone: thrown by an append of it, answered
 * [AppendOutcome.Unwritable] for its streams in a group, whose other types commit. A `42501` no type's table grant
 * explains (row-level security, the partition counters) keeps its unknown answer.
 *
 * Each test has a schema and a role of its own, which the admin's connections act as (`SET ROLE`): the admin creates
 * the log and the tables a test names, and grants the role the format table, the counters and the registry in full.
 */
class PostgresTypeGrantRefusalTest : PostgresLogFixtures() {
    private val order = AggregateType(CONTEXT, ORDER)
    private val refund = AggregateType(CONTEXT, REFUND)
    private val cart = AggregateType(CONTEXT, CART)

    @Test
    fun `a table the account may not create under ddl auto refuses its type alone and the group commits the others`() =
        withAccount(mapOf(ORDER to ALL)) { account ->
            runBlocking {
                val log = account.open(Ddl.AUTO)
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                log.read(group[0].ref).toList().single().version.assert().isEqualTo(1)
                val alone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }
                alone.message.assert().startsWith(
                    "The store's account may not make sure of the log table ${baseOf(REFUND)} of the aggregate " +
                        "$REFUND in $CONTEXT ("
                )
                alone.message.assert().doesNotContain("r-x-1", "r-z-1")
                alone.deniedState().assert().isEqualTo(INSUFFICIENT_PRIVILEGE)
                outcomes[1].assertRefusedAs(alone)
                ((outcomes[1] as AppendOutcome.Unwritable).cause as IllegalStateException).deniedState()
                    .assert().isEqualTo(INSUFFICIENT_PRIVILEGE)
                account.exists(REFUND).assert().isFalse()
            }
        }

    @Test
    fun `a table the account may not insert into refuses its type alone at the write and the group commits the others`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE")) { account ->
            runBlocking {
                val log = account.open(Ddl.VALIDATE)
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                log.read(group[0].ref).toList().single().version.assert().isEqualTo(1)
                val alone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }
                alone.message.assert().isEqualTo(lacking(REFUND))
                outcomes[1].assertRefusedAs(alone)
                account.rows(REFUND).assert().isEqualTo(0)
            }
        }

    @Test
    fun `a table the account may not read refuses its type alone, naming SELECT`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "INSERT, UPDATE")) { account ->
            runBlocking {
                val log = account.open(Ddl.VALIDATE)
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                val alone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }
                alone.message.assert().isEqualTo(lacking(REFUND, "SELECT"))
                outcomes[1].assertRefusedAs(alone)
                account.rows(REFUND).assert().isEqualTo(0)
            }
        }

    @Test
    fun `under ddl none a re-read of a missing table that fails leaves the chunk and an append alone unknown`() =
        withAccount(mapOf(ORDER to ALL)) { account ->
            runBlocking {
                // Once a statement met no table, the third existence read on: past the two of the tables' check again,
                // the ones that would refuse the missing table. The call sends again once, then answers as main.
                var armed = false
                var reads = 0
                val failing = onPrepare(account.dataSource) { sql ->
                    if ("INSERT INTO" in sql) armed = true
                    if (armed && "to_regclass" in sql && ++reads >= 3) {
                        throw SQLException("The table is not read.", "XX000")
                    }
                }
                val log = account.open(Ddl.NONE, failing)
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Unknown::class.java) }
                // Alone, one existence read of the table's check comes before the one that would refuse it.
                reads = 1
                log.append(stream(refund.ref("t", "z"), 1)).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                log.read(group[0].ref).toList().assert().isEmpty()
            }
        }

    @Test
    fun `two of three types without INSERT are each refused, and the third commits`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE", CART to "SELECT, UPDATE")) { account ->
            runBlocking {
                val log = account.open(Ddl.VALIDATE)
                val group = listOf(
                    stream(refund.ref("t", "x"), 1),
                    stream(order.ref("t", "a"), 1),
                    stream(cart.ref("t", "c"), 1),
                    stream(refund.ref("t", "x"), 2),
                    stream(order.ref("t", "b"), 1),
                )

                val outcomes = log.appendAll(group.map { Append.of(it) })

                listOf(1, 4).forEach { at ->
                    outcomes[at].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    log.read(group[at].ref).toList().single().version.assert().isEqualTo(1)
                }
                val refundAlone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }
                val cartAlone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(cart.ref("t", "z"), 1)) }
                }
                refundAlone.message.assert().isEqualTo(lacking(REFUND))
                cartAlone.message.assert().isEqualTo(lacking(CART))
                listOf(0, 3).forEach { outcomes[it].assertRefusedAs(refundAlone) }
                outcomes[2].assertRefusedAs(cartAlone)
            }
        }

    @Test
    fun `a type without INSERT in a later chunk is refused alone, after the first chunk committed`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE")) { account ->
            runBlocking {
                val log = account.open(Ddl.VALIDATE)
                val first = (1..STATEMENT_STREAMS).map { stream(order.ref("t", "a$it"), 1) }
                val second = listOf(stream(refund.ref("t", "x"), 1), stream(order.ref("t", "b"), 1))

                val outcomes = log.appendAll((first + second).map { Append.of(it) })

                outcomes.filterIndexed { at, _ -> at != STATEMENT_STREAMS }
                    .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
                log.read(second[1].ref).toList().single().version.assert().isEqualTo(1)
                val alone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }
                outcomes[STATEMENT_STREAMS].assertRefusedAs(alone)
                log.head(0).assert().isEqualTo(STATEMENT_STREAMS + 1L)
            }
        }

    @Test
    fun `a grant given back before the grants are read leaves the chunk unknown, not thrown`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE")) { account ->
            runBlocking {
                val read = AtomicInteger()
                val granting = onGrantRead(account.dataSource) {
                    read.incrementAndGet()
                    account.admin("GRANT INSERT ON TABLE ${account.schema}.${logOf(REFUND)} TO ${account.role}")
                }
                val log = account.open(Ddl.VALIDATE, granting)
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Unknown::class.java) }
                read.get().assert().isGreaterThan(0)
                log.read(group[0].ref).toList().assert().isEmpty()
            }
        }

    @Test
    fun `a read of the grants that fails leaves the chunk and an append alone unknown, not thrown`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE")) { account ->
            runBlocking {
                val read = AtomicInteger()
                val failing = onGrantRead(account.dataSource) {
                    read.incrementAndGet()
                    throw SQLException("The grants are not read.", "XX000")
                }
                val log = account.open(Ddl.VALIDATE, failing)
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Unknown::class.java) }
                log.append(stream(refund.ref("t", "z"), 1)).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                read.get().assert().isGreaterThan(1)
                log.read(group[0].ref).toList().assert().isEmpty()
            }
        }

    @Test
    fun `a row-level security refusal with every grant present leaves the chunk and an append alone unknown`() =
        withAccount(mapOf(ORDER to ALL, REFUND to ALL)) { account ->
            runBlocking {
                val table = "${account.schema}.${logOf(REFUND)}"
                account.admin("ALTER TABLE $table ENABLE ROW LEVEL SECURITY")
                account.admin("ALTER TABLE $table FORCE ROW LEVEL SECURITY")
                val log = account.open(Ddl.VALIDATE)
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes.forEach { outcome ->
                    outcome.assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                    outcome.deniedState().assert().isEqualTo(INSUFFICIENT_PRIVILEGE)
                }
                log.append(stream(refund.ref("t", "z"), 1)).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                account.rows(REFUND).assert().isEqualTo(0)
                log.read(group[0].ref).toList().assert().isEmpty()
            }
        }

    @Test
    fun `the partition counters denied leave the chunk and an append alone unknown`() =
        withAccount(mapOf(ORDER to ALL, REFUND to ALL)) { account ->
            runBlocking {
                val log = account.open(Ddl.VALIDATE)
                log.append(stream(order.ref("t", "w"), 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                val counters = PostgresEventLogTables(CONTEXT).partitions
                account.admin("REVOKE UPDATE ON TABLE ${account.schema}.$counters FROM ${account.role}")
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes.forEach { outcome ->
                    outcome.assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                    outcome.deniedState().assert().isEqualTo(INSUFFICIENT_PRIVILEGE)
                }
                log.append(stream(refund.ref("t", "z"), 1)).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                log.head(0).assert().isEqualTo(1L)
            }
        }

    @Test
    fun `a type without INSERT met while a definitely aborted group is appended one by one is refused there`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE")) { account ->
            runBlocking {
                // A NUL PostgreSQL refuses in a text column fails the group's statement before its privileges are
                // checked: a definite abort, after which each stream is appended alone.
                val log = account.open(Ddl.VALIDATE)
                val refused = stream(order.ref("t", "n"), 1)
                    .let { it.copyWith(commandType = it.commandType + "\u0000") }
                val group = listOf(
                    stream(order.ref("t", "a"), 1),
                    refused,
                    stream(refund.ref("t", "x"), 1),
                    stream(refund.ref("t", "x"), 2),
                    stream(order.ref("t", "b"), 1),
                )

                val outcomes = log.appendAll(group.map { Append.of(it) })

                listOf(0, 4).forEach { at ->
                    outcomes[at].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    log.read(group[at].ref).toList().single().version.assert().isEqualTo(1)
                }
                outcomes[1].assert().isInstanceOf(AppendOutcome.Rejected::class.java)
                val alone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }
                listOf(2, 3).forEach { outcomes[it].assertRefusedAs(alone) }
            }
        }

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
    fun `a type granted INSERT and SELECT on its columns alone is not refused for another type's 42501`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "UPDATE")) { account ->
            runBlocking {
                // Refund holds INSERT and SELECT on each of its columns and not on its table, so its appends succeed;
                // order's row-level security, with no policy for the role, refuses the group's insert (42501).
                val refundTable = "${account.schema}.${logOf(REFUND)}"
                val columns = account.columns(REFUND)
                account.admin("GRANT INSERT ($columns), SELECT ($columns) ON TABLE $refundTable TO ${account.role}")
                val orderTable = "${account.schema}.${logOf(ORDER)}"
                account.admin("ALTER TABLE $orderTable ENABLE ROW LEVEL SECURITY")
                account.admin("ALTER TABLE $orderTable FORCE ROW LEVEL SECURITY")
                val kinds = mutableListOf<String>()
                val log = account.open(Ddl.VALIDATE, recording(account.dataSource, kinds))
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                val sent = kinds.toList()
                outcomes.map { it.javaClass.simpleName }.assert().describedAs("statements $sent")
                    .isEqualTo(listOf("Unknown", "Unknown"))
                outcomes.forEach { it.deniedState().assert().isEqualTo(INSUFFICIENT_PRIVILEGE) }
                sent.assert().isEqualTo(listOf(GROUP, GRANTS, GRANTS))
                log.append(stream(refund.ref("t", "z"), 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                account.rows(REFUND).assert().isEqualTo(1)
                account.rows(ORDER).assert().isEqualTo(0)
            }
        }

    @Test
    fun `a lookup refused for a privilege after the statement wrote nothing leaves the append unknown, not thrown`() =
        withAccount(mapOf(ORDER to ALL)) { account ->
            runBlocking {
                // The second append of version 1, with another request, writes nothing (its version check takes no
                // sequence); SELECT is revoked as its request's lookup is prepared, which PostgreSQL then refuses.
                val kinds = mutableListOf<String>()
                var armed = false
                val revoking = recording(account.dataSource, kinds) { kind ->
                    if (armed && kind == LOOKUP) {
                        armed = false
                        account.admin("REVOKE SELECT ON TABLE ${account.schema}.${logOf(ORDER)} FROM ${account.role}")
                    }
                }
                val log = account.open(Ddl.VALIDATE, revoking)
                val first = stream(order.ref("t", "a"), 1)
                log.append(first).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                kinds.clear()
                armed = true

                val outcome = log.append(first.copyWith(commandId = "c-again", requestId = "r-again"))

                outcome.assert().describedAs("statements $kinds").isInstanceOf(AppendOutcome.Unknown::class.java)
                outcome.deniedState().assert().isEqualTo(INSUFFICIENT_PRIVILEGE)
                kinds.assert().isEqualTo(listOf(ALONE, LOOKUP))
                account.rows(ORDER).assert().isEqualTo(1)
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

    /** [target], whose connections add to [kinds] the kind of each append or grant read prepared, then run [before]. */
    private fun recording(
        target: DataSource,
        kinds: MutableList<String>,
        before: (String) -> Unit = {},
    ): DataSource = onPrepare(target) { sql ->
        kindOf(sql)?.let { kind ->
            kinds += kind
            before(kind)
        }
    }

    /** Which append statement [sql] is, a read of the table grants, or a lookup of a request; null for any other. */
    private fun kindOf(sql: String): String? = when {
        "unnest(?::integer[]" in sql -> ARRAYS
        "WITH input (ord, branch, part," in sql -> ACROSS
        "WITH input (ord, branch," in sql -> GROUP
        "WITH current AS" in sql -> ALONE
        "_privilege(r, " in sql -> GRANTS
        "AND request_id = ?" in sql -> LOOKUP
        else -> null
    }

    /**
     * Runs [block] with an account of a schema of its own: the admin made the log and the tables of [tables]' aggregates,
     * granting each its privileges, and every privilege on the format table, the counters and the registry; the log has
     * [partitions] partitions.
     */
    private fun withAccount(tables: Map<String, String>, partitions: Int = PARTITIONS, block: (Account) -> Unit) {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(SUFFIX_LENGTH)
        val schema = "refusal_$suffix"
        val role = "wow_refusal_$suffix"
        val adminPool = schemaPool(schema, WowContainers.postgres.username, WowContainers.postgres.password)
        try {
            // Inside the try, so that a schema made before a refused role is dropped with it.
            executeAsAdmin("CREATE SCHEMA $schema")
            executeAsAdmin("CREATE ROLE $role")
            PostgresEventLog(adminPool, CONTEXT, partitions).also { log ->
                log.createSchema()
                tables.keys.forEach { log.createTable(it) }
            }
            val names = PostgresEventLogTables(CONTEXT)
            executeAsAdmin("GRANT USAGE ON SCHEMA $schema TO $role")
            executeAsAdmin("GRANT SELECT, INSERT, UPDATE ON TABLE $schema.${PostgresFormat.TABLE} TO $role")
            executeAsAdmin("GRANT SELECT, INSERT, UPDATE ON TABLE $schema.${names.partitions} TO $role")
            executeAsAdmin("GRANT SELECT, INSERT, UPDATE ON TABLE $schema.${PostgresEventLogTables.REGISTRY} TO $role")
            tables.forEach { (aggregate, grant) ->
                executeAsAdmin("GRANT $grant ON TABLE $schema.${logOf(aggregate)} TO $role")
            }
            // Connected as the admin, then acting as the role: the suite's other pools may hold every connection slot
            // but the superusers' reserved ones, and the role's privileges are what PostgreSQL checks either way.
            rolePool(schema, role).use { rolePool -> block(Account(schema, role, rolePool, partitions)) }
        } finally {
            adminPool.close()
            executeAsAdmin("DROP SCHEMA IF EXISTS $schema CASCADE")
            executeAsAdmin("DROP ROLE IF EXISTS $role")
        }
    }

    private inner class Account(
        val schema: String,
        val role: String,
        val dataSource: DataSource,
        val partitions: Int,
    ) {
        /** The log as the account opens it under [ddl], through [through], binding as arrays above [arraysAbove]. */
        fun open(
            ddl: Ddl,
            through: DataSource = dataSource,
            arraysAbove: Int = PostgresBatches.ARRAYS_ABOVE,
        ): PostgresEventLog = PostgresEventLog(
            through,
            CONTEXT,
            partitions,
            options = PostgresEventLogOptions(ddl = ddl, arraysAbove = arraysAbove),
        ).also { it.createSchema() }

        fun admin(sql: String) = executeAsAdmin(sql)

        /** Whether [aggregate]'s log table exists. */
        fun exists(aggregate: String): Boolean =
            query("SELECT to_regclass('$schema.${logOf(aggregate)}') IS NOT NULL") { it.getBoolean(1) }

        /** The columns of [aggregate]'s log table, quoted and separated by commas, as the admin reads them. */
        fun columns(aggregate: String): String = query(
            "SELECT string_agg(quote_ident(column_name), ', ' ORDER BY ordinal_position) " +
                "FROM information_schema.columns WHERE (quote_ident(table_schema) || '.' || " +
                "quote_ident(table_name))::regclass = '$schema.${logOf(aggregate)}'::regclass"
        ) { it.getString(1) }

        /** The rows of [aggregate]'s log table, as the admin reads them. */
        fun rows(aggregate: String): Int = query("SELECT count(*) FROM $schema.${logOf(aggregate)}") { it.getInt(1) }

        private fun <T> query(sql: String, read: (java.sql.ResultSet) -> T): T =
            PostgresFixture.dataSource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(sql).use { rows ->
                        rows.next()
                        read(rows)
                    }
                }
            }
    }

    /** [target], whose connections run [before] when a statement reading the table grants is prepared. */
    private fun onGrantRead(target: DataSource, before: () -> Unit): DataSource =
        onPrepare(target) { sql -> if ("has_any_column_privilege" in sql) before() }

    /** [target], whose connections run [before] with each statement's text as it is prepared. */
    private fun onPrepare(target: DataSource, before: (String) -> Unit): DataSource {
        fun <T : Any> proxy(type: Class<T>, delegate: T): T = type.cast(
            Proxy.newProxyInstance(
                type.classLoader,
                arrayOf(type),
                InvocationHandler { _, method, args ->
                    if (method.name == "prepareStatement") (args?.firstOrNull() as? String)?.let(before)
                    val result = try {
                        method.invoke(delegate, *(args ?: emptyArray()))
                    } catch (failure: InvocationTargetException) {
                        throw failure.targetException
                    }
                    if (method.name == "getConnection") proxy(Connection::class.java, result as Connection) else result
                },
            ),
        )
        return proxy(DataSource::class.java, target)
    }

    /** A pool of the admin's connections to [schema], each acting as [role] from its start (`SET ROLE`). */
    private fun rolePool(schema: String, role: String): HikariDataSource =
        schemaPool(schema, WowContainers.postgres.username, WowContainers.postgres.password, "SET ROLE $role")

    private fun schemaPool(schema: String, user: String, password: String, init: String? = null): HikariDataSource {
        val url = WowContainers.postgres.jdbcUrl
        return HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = url + (if ('?' in url) "&" else "?") + "currentSchema=$schema"
                username = user
                this.password = password
                maximumPoolSize = 2
                minimumIdle = 0
                connectionInitSql = init
            },
        )
    }

    private fun executeAsAdmin(sql: String) {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute(sql) }
        }
    }

    private fun logOf(aggregate: String) = PostgresEventLogTables(CONTEXT).aggregate(aggregate).log

    private fun baseOf(aggregate: String) = PostgresEventLogTables(CONTEXT).aggregate(aggregate).base

    /** What an append of [aggregate], whose table the account may read and not insert into, throws. */
    private fun lacking(aggregate: String, privileges: String = "INSERT") =
        "The store's account lacks $privileges on the log table ${baseOf(aggregate)} of the aggregate $aggregate in " +
            "$CONTEXT, which an append of it needs: PostgreSQL refused the append, which wrote nothing. Grant " +
            "$privileges on ${baseOf(aggregate)} to the store's account."

    /** The SQLSTATE of the [SQLException] this failure, or the outcome's, carries. */
    private fun Throwable.deniedState(): String? =
        causesOf(this).filterIsInstance<SQLException>().firstOrNull()?.sqlState

    private fun AppendOutcome.deniedState(): String? = (this as AppendOutcome.Unknown).cause.deniedState()

    private fun AppendOutcome.assertRefusedAs(alone: IllegalStateException) {
        val cause = (this as AppendOutcome.Unwritable).cause
        cause.assert().isInstanceOf(IllegalStateException::class.java)
        cause.message.assert().isEqualTo(alone.message)
    }

    private companion object {
        const val CONTEXT = "refusal"
        const val ORDER = "order"
        const val REFUND = "refund"
        const val CART = "cart"
        const val ALL = "SELECT, INSERT, UPDATE"
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val UNDEFINED_TABLE = "42P01"
        const val SUFFIX_LENGTH = 10
        const val TWO_PARTITIONS = 2

        /** The statements [kindOf] tells apart. */
        const val ACROSS = "across"
        const val ARRAYS = "arrays"
        const val GROUP = "group"
        const val ALONE = "alone"
        const val GRANTS = "grants"
        const val LOOKUP = "lookup"

        /** The streams of one statement, as the log cuts a group ([PostgresLogAppender.appendAll]). */
        const val STATEMENT_STREAMS = 1000
    }
}
