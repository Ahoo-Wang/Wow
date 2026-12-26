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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.Test

/**
 * What a PostgreSQL store's account needs to say which logs the store holds ([HeldLogs], #10783): `SELECT` on the
 * registry, where the database has one, and on the log tables it lists. A role of a store that keeps snapshots alone
 * beside the log has neither by itself; the refusal (`42501`) names the grant.
 */
class PostgresHeldLogsGrantTest : PostgresGrantRefusalFixture() {
    private fun Account.placeOf(type: AggregateType): Any? {
        val store = PostgresStore(StoreConfig.of("snapshots", PostgresStoreProvider.TYPE), dataSource)
        return runBlocking { checkNotNull(store.facet(HeldLogs::class.java)).placeOf(type) }
    }

    private fun Account.types(): Set<AggregateType> {
        val store = PostgresStore(StoreConfig.of("snapshots", PostgresStoreProvider.TYPE), dataSource)
        return runBlocking { checkNotNull(store.facet(HeldLogs::class.java)).types() }
    }

    private fun Account.outside(type: AggregateType, tenant: String): AggregateRef? {
        val store = PostgresStore(StoreConfig.of("main", PostgresStoreProvider.TYPE), dataSource)
        return runBlocking { checkNotNull(store.facet(HeldLogs::class.java)).outside(type, tenant) }
    }

    @Test
    fun `an account needs no more to say which aggregates are outside a tenant, and is refused by name without it`() {
        withAccount(mapOf(ORDER to "INSERT")) { account ->
            val registry = PostgresEventLogTables.REGISTRY
            account.admin("REVOKE ALL ON TABLE ${account.schema}.$registry FROM ${account.role}")
            assertThrownBy<IllegalStateException> { account.outside(order, "shared") }
                .hasMessageContaining("This store's account may not read the registry $registry")
                .hasMessageContaining("commits of $CONTEXT.$ORDER outside the tenant shared")
                .hasMessageContaining("Grant the store's account SELECT on $registry")

            account.admin("GRANT SELECT ON TABLE ${account.schema}.$registry TO ${account.role}")
            account.outside(refund, "shared").assert().isNull()
            assertThrownBy<IllegalStateException> { account.outside(order, "shared") }
                .hasMessageContaining("This store's account may not read the log table ${baseOf(ORDER)}")
                .hasMessageContaining("Grant the store's account SELECT on ${baseOf(ORDER)}")

            val table = "${account.schema}.${logOf(ORDER)}"
            account.admin("GRANT SELECT, UPDATE ON TABLE $table TO ${account.role}")
            runBlocking { account.open(Ddl.NONE).append(stream("o-1", 1, tenant = "A", aggregate = order)) }
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            account.admin("REVOKE INSERT, UPDATE ON TABLE $table FROM ${account.role}")
            account.outside(order, "A").assert().isNull()
            account.outside(order, "shared").assert().isEqualTo(order.ref("A", "o-1"))
        }
    }

    @Test
    fun `an account that may not read the registry or a log table is refused by name, and SELECT on both is enough`() {
        withAccount(mapOf(ORDER to "INSERT")) { account ->
            val registry = PostgresEventLogTables.REGISTRY
            account.admin("REVOKE ALL ON TABLE ${account.schema}.$registry FROM ${account.role}")
            assertThrownBy<IllegalStateException> { account.placeOf(order) }
                .hasMessageContaining("This store's account may not read the registry $registry")
                .hasMessageContaining("$CONTEXT.$ORDER")
                .hasMessageContaining("Grant the store's account SELECT on $registry")
            assertThrownBy<IllegalStateException> { account.types() }
                .hasMessageContaining("This store's account may not read the registry $registry")
                .hasMessageContaining("Grant the store's account SELECT on $registry")

            account.admin("GRANT SELECT ON TABLE ${account.schema}.$registry TO ${account.role}")
            account.types().assert().containsExactly(order)
            // Nothing more is asked of the account for a type the registry does not list.
            account.placeOf(refund).assert().isNull()
            assertThrownBy<IllegalStateException> { account.placeOf(order) }
                .hasMessageContaining("This store's account may not read the log table ${baseOf(ORDER)}")
                .hasMessageContaining("Grant the store's account SELECT on ${baseOf(ORDER)}")

            val table = "${account.schema}.${logOf(ORDER)}"
            account.admin("GRANT SELECT, UPDATE ON TABLE $table TO ${account.role}")
            account.placeOf(order).assert().isNull()
            runBlocking { account.open(Ddl.NONE).append(stream("o-1", 1, aggregate = order)) }
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            account.admin("REVOKE INSERT, UPDATE ON TABLE $table FROM ${account.role}")
            account.placeOf(order).assert().isNotNull()
        }
    }
}
