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

package me.ahoo.wow.postgres.subscription

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.subscription.Lease
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import javax.sql.DataSource

/**
 * A store an earlier 10.0 beta wrote keeps its leases and checkpoints under the column `subscription_group`, which
 * this version names `lease_group`. Such a store is refused at start under `auto` and `validate`, naming the key the
 * stores rely on; the statements Operate › Upgrades gives (`upgrade/lease-group.sql`, the page's sample) carry it
 * over, and the stores then read every checkpoint and lease it held, a lease's epoch included.
 */
class PostgresLeaseGroupUpgradeTest {
    @Test
    fun `an earlier beta's store should be refused at start, and read whole once the published statements ran`(): Unit =
        runBlocking {
            PostgresFixture.isolated("lease_group").use { dataSource ->
                earlierStore(dataSource)
                listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                    assertThrows<IllegalStateException> {
                        PostgresCheckpointStore(dataSource, ddl = ddl).createSchema()
                    }.message.assert()
                        .contains("wow_checkpoint has no unique key on (lease_group, subscription, partition)")
                    assertThrows<IllegalStateException> {
                        PostgresLeaseStore(dataSource, ddl = ddl).use { it.createSchema() }
                    }.message.assert().contains("wow_lease has no unique key on (lease_group, partition)")
                }

                statements().forEach { execute(dataSource, it) }

                // validate first: the statements leave nothing for auto to make.
                listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
                    PostgresCheckpointStore(dataSource, ddl = ddl).createSchema()
                    PostgresLeaseStore(dataSource, ddl = ddl).use { it.createSchema() }
                }
                val checkpoints = PostgresCheckpointStore(dataSource)
                checkpoints.load(GROUP, SUBSCRIPTION, 0).assert().isEqualTo(POSITION)
                checkpoints.load(OTHER_GROUP, SUBSCRIPTION, 0).assert().isEqualTo(OTHER_POSITION)
                PostgresLeaseStore(dataSource).use { leases ->
                    leases.owners(GROUP).assert().containsExactly(Lease.of(GROUP, 0, OWNER, EPOCH, EXPIRES_AT))
                }
            }
        }

    /**
     * The tables an earlier 10.0 beta made, with their format records, holding a lease and a checkpoint of two groups
     * at one subscription and partition: this version's schema, recorded, with both tables made again as that beta's
     * statements made them.
     */
    private fun earlierStore(dataSource: DataSource) {
        PostgresLeaseStore(dataSource).use { it.createSchema() }
        PostgresCheckpointStore(dataSource).createSchema()
        listOf(
            "DROP TABLE wow_lease",
            "DROP TABLE wow_checkpoint",
            """
            CREATE TABLE wow_lease (
                subscription_group text COLLATE "C" NOT NULL,
                partition integer NOT NULL,
                owner text NOT NULL,
                epoch bigint NOT NULL,
                expires_at bigint NOT NULL,
                PRIMARY KEY (subscription_group, partition)
            )
            """.trimIndent(),
            """
            CREATE TABLE wow_checkpoint (
                subscription_group text COLLATE "C" NOT NULL,
                subscription text COLLATE "C" NOT NULL,
                partition integer NOT NULL,
                position bigint NOT NULL,
                PRIMARY KEY (subscription_group, subscription, partition)
            )
            """.trimIndent(),
            "INSERT INTO wow_lease VALUES ('$GROUP', 0, '$OWNER', $EPOCH, $EXPIRES_AT)",
            "INSERT INTO wow_checkpoint VALUES ('$GROUP', '$SUBSCRIPTION', 0, $POSITION)",
            "INSERT INTO wow_checkpoint VALUES ('$OTHER_GROUP', '$SUBSCRIPTION', 0, $OTHER_POSITION)",
        ).forEach { execute(dataSource, it) }
    }

    /** The statements of `upgrade/lease-group.sql`, as an operator runs them: one per `;`. */
    private fun statements(): List<String> =
        checkNotNull(javaClass.classLoader.getResource(STATEMENTS)) { "$STATEMENTS is missing." }.readText()
            .split(';').map { it.trim() }.filter { it.isNotEmpty() }

    private fun execute(dataSource: DataSource, sql: String) {
        dataSource.connection.use { connection -> connection.createStatement().use { it.execute(sql) } }
    }

    private companion object {
        const val STATEMENTS = "upgrade/lease-group.sql"
        const val GROUP = "shop-service/shop"
        const val OTHER_GROUP = "shop-service/shop#topic"
        const val SUBSCRIPTION = "wow.snapshot"
        const val OWNER = "node-a"
        const val EPOCH = 5L
        const val POSITION = 42L
        const val OTHER_POSITION = 7L

        /** 2100-01-01, so the lease is held whatever the clock says. */
        const val EXPIRES_AT = 4_102_444_800_000L
    }
}
