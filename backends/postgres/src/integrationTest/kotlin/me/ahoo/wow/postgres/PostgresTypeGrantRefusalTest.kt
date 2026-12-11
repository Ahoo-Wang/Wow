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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * #8088 on PostgreSQL, for a store's account that lacks a grant: a privilege missing while the store makes sure of a
 * type's table (`42501` from the check), or a statement PostgreSQL refused for a privilege (`42501` at the write) on a
 * type whose table the account may not insert into, refuses that type alone: thrown by an append of it, answered
 * [AppendOutcome.Unwritable] for its streams in a group, whose other types commit. Revoking `UPDATE` on the partition
 * counters table refuses every type of the context the same way (#8756). A `42501` no table grant explains (row-level
 * security) keeps its unknown answer.
 *
 * The groups across partitions are [PostgresCrossPartitionGrantRefusalTest]'s; the account each test acts as is
 * [PostgresGrantRefusalFixture]'s.
 */
class PostgresTypeGrantRefusalTest : PostgresGrantRefusalFixture() {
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
    fun `the partition counters denied refuse the chunk unwritable and an append alone, naming UPDATE`() =
        withAccount(mapOf(ORDER to ALL, REFUND to ALL)) { account ->
            runBlocking {
                val log = account.open(Ddl.VALIDATE)
                log.append(stream(order.ref("t", "w"), 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                val tables = PostgresEventLogTables(CONTEXT)
                account.admin("REVOKE UPDATE ON TABLE ${account.schema}.${tables.partitions} FROM ${account.role}")
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })
                val alone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }

                alone.message.assert().isEqualTo(
                    "The store's account lacks UPDATE on the partition counters table ${tables.partitionsBase} of " +
                        "$CONTEXT, which every append needs: PostgreSQL refused the append, which wrote nothing. " +
                        "Grant UPDATE on ${tables.partitionsBase} to the store's account."
                )
                outcomes.forEach { it.assertRefusedAs(alone) }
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
                sent.assert().isEqualTo(listOf(GROUP, GRANTS, GRANTS, GRANTS))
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
    fun `a table dropped before its grants are read refuses no type and leaves the chunk unknown, not thrown`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE")) { account ->
            runBlocking {
                // Refund lacks INSERT, so PostgreSQL refuses the group's statement for a privilege (42501); refund's
                // table is dropped as its grants' read, the first, is prepared, which then finds no table.
                val kinds = mutableListOf<String>()
                val dropping = recording(account.dataSource, kinds) { kind ->
                    if (kind == GRANTS && kinds.count { it == GRANTS } == 1) {
                        account.admin("DROP TABLE ${account.schema}.${logOf(REFUND)}")
                    }
                }
                val log = account.open(Ddl.VALIDATE, dropping)
                val group = listOf(stream(refund.ref("t", "x"), 1), stream(order.ref("t", "a"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                val sent = kinds.toList()
                outcomes.map { it.javaClass.simpleName }.assert().describedAs("statements $sent")
                    .isEqualTo(listOf("Unknown", "Unknown"))
                outcomes.forEach { it.deniedState().assert().isEqualTo(INSUFFICIENT_PRIVILEGE) }
                sent.assert().isEqualTo(listOf(GROUP, GRANTS, GRANTS, GRANTS))
                account.exists(REFUND).assert().isFalse()
                account.rows(ORDER).assert().isEqualTo(0)
            }
        }

    @Test
    fun `INSERT revoked on a table made again after a 42P01 refuses an append alone, naming INSERT`() =
        withAccount(mapOf(REFUND to ALL)) { account ->
            runBlocking {
                val kinds = mutableListOf<String>()
                val log = account.open(Ddl.AUTO, remadeRevoked(account, kinds))

                val alone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "x"), 1)) }
                }

                alone.message.assert().describedAs("statements $kinds").isEqualTo(lacking(REFUND))
                kinds.assert().isEqualTo(listOf(ALONE, ALONE, GRANTS))
                account.rows(REFUND).assert().isEqualTo(0)
            }
        }

    @Test
    fun `INSERT revoked on a table made again after a 42P01 refuses a group of one stream, naming INSERT`() =
        withAccount(mapOf(REFUND to ALL)) { account ->
            runBlocking {
                val kinds = mutableListOf<String>()
                val log = account.open(Ddl.AUTO, remadeRevoked(account, kinds))

                val outcomes = log.appendAll(listOf(Append.of(stream(refund.ref("t", "x"), 1))))

                outcomes.map { it.javaClass.simpleName }.assert().describedAs("statements $kinds")
                    .isEqualTo(listOf("Unwritable"))
                (outcomes.single() as AppendOutcome.Unwritable).cause.message.assert().isEqualTo(lacking(REFUND))
                kinds.assert().isEqualTo(listOf(ALONE, ALONE, GRANTS))
                account.rows(REFUND).assert().isEqualTo(0)
            }
        }

    /**
     * [account]'s connections, which add to [kinds] the statements [recording] tells apart: refund's table is dropped
     * as the first append statement is prepared (42P01), the store makes it again under `ddl: auto` (the role, given
     * CREATE on the schema, then owns it), and INSERT on it is revoked from the role as the statement sent again is.
     */
    private fun remadeRevoked(account: Account, kinds: MutableList<String>): DataSource {
        account.admin("GRANT CREATE ON SCHEMA ${account.schema} TO ${account.role}")
        val table = "${account.schema}.${logOf(REFUND)}"
        return recording(account.dataSource, kinds) { kind ->
            if (kind == ALONE) {
                when (kinds.count { it == ALONE }) {
                    1 -> account.admin("DROP TABLE $table")
                    2 -> account.admin("REVOKE INSERT ON TABLE $table FROM ${account.role}")
                }
            }
        }
    }

    /** The columns of [aggregate]'s log table, quoted and separated by commas, as the admin reads them. */
    private fun Account.columns(aggregate: String): String = query(
        "SELECT string_agg(quote_ident(column_name), ', ' ORDER BY ordinal_position) " +
            "FROM information_schema.columns WHERE (quote_ident(table_schema) || '.' || " +
            "quote_ident(table_name))::regclass = '$schema.${logOf(aggregate)}'::regclass"
    ) { it.getString(1) }

    /** [target], whose connections run [before] when a statement reading the table grants is prepared. */
    private fun onGrantRead(target: DataSource, before: () -> Unit): DataSource =
        onPrepare(target) { sql -> if ("has_any_column_privilege" in sql) before() }

    private companion object {
        const val CART = "cart"
        const val INSUFFICIENT_PRIVILEGE = "42501"

        /** The streams of one statement, as the log cuts a group ([PostgresLogGroupAppender.appendAll]). */
        const val STATEMENT_STREAMS = 1000
    }
}
