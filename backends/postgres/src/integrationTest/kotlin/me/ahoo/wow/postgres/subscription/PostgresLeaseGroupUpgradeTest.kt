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
import me.ahoo.wow.spi.subscription.Checkpoint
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

    @Test
    fun `the published statement deletes the checkpoints of no incarnation of the groups a refusal names alone`(): Unit =
        runBlocking {
            PostgresFixture.isolated("unnamed_checkpoints").use { dataSource ->
                earlierStore(dataSource)
                listOf(
                    // A topic subscription's, as the pre-release kept it (#8064), and a marker of this version.
                    "INSERT INTO wow_checkpoint VALUES ('$TOPIC_GROUP', '$READER', 0, 3)",
                    "INSERT INTO wow_checkpoint VALUES ('$TOPIC_GROUP', 'wow.incarnation#$ID', 0, 0)",
                    "INSERT INTO wow_checkpoint VALUES ('$TOPIC_GROUP#$ID', '$READER', 0, 9)",
                    // The intake's, beside the log subscriptions' own under the context's log group.
                    "INSERT INTO wow_checkpoint VALUES ('$GROUP', 'wow.commands', 0, 4)",
                    "INSERT INTO wow_checkpoint VALUES ('$GROUP', 'wow.ledger.commands', 1, 5)",
                    "INSERT INTO wow_checkpoint VALUES ('$OTHER_GROUP', 'wow.commands', 0, 6)",
                    // Another service's, which shares the database.
                    "INSERT INTO wow_checkpoint VALUES ('other-service/topic:wow.sales.order.state', '$READER', 0, 1)",
                    "INSERT INTO wow_checkpoint VALUES ('shop-serviceX/topic:wow.sales.order.state', '$READER', 0, 2)",
                    // The service's groups the refusal does not name: another topic's, another context's intake.
                    "INSERT INTO wow_checkpoint VALUES ('$KEPT_TOPIC', '$READER', 0, 7)",
                    "INSERT INTO wow_checkpoint VALUES ('$KEPT_INTAKE', 'wow.commands', 0, 8)",
                ).forEach { execute(dataSource, it) }
                statements().forEach { execute(dataSource, it) }

                statements(UNNAMED).forEach { execute(dataSource, it) }

                val checkpoints = PostgresCheckpointStore(dataSource)
                checkpoints.list(TOPIC_GROUP).map { it.subscription }.assert().containsExactly("wow.incarnation#$ID")
                checkpoints.load("$TOPIC_GROUP#$ID", READER, 0).assert().isEqualTo(9L)
                checkpoints.list(GROUP).map { it.subscription }.assert().containsExactly(SUBSCRIPTION)
                checkpoints.list(OTHER_GROUP).map { it.subscription }.assert()
                    .containsExactlyInAnyOrder(SUBSCRIPTION, "wow.commands")
                checkpoints.load("other-service/topic:wow.sales.order.state", READER, 0).assert().isEqualTo(1L)
                checkpoints.load("shop-serviceX/topic:wow.sales.order.state", READER, 0).assert().isEqualTo(2L)
                checkpoints.load(KEPT_TOPIC, READER, 0).assert().isEqualTo(7L)
                checkpoints.load(KEPT_INTAKE, "wow.commands", 0).assert().isEqualTo(8L)
            }
        }

    @Test
    fun `a topic's statement given a context's log group by mistake neither moves nor deletes its checkpoints`(): Unit =
        runBlocking {
            PostgresFixture.isolated("misnamed_checkpoints").use { dataSource ->
                // The earlier store's log subscription's checkpoint under the context's group, and the intake's.
                earlierStore(dataSource)
                execute(dataSource, "INSERT INTO wow_checkpoint VALUES ('$GROUP', 'wow.commands', 1, 5)")
                statements().forEach { execute(dataSource, it) }

                // The first statement of each, the topic's, with the intake's group where the topic's is.
                listOf(ADOPT, UNNAMED).forEach { resource ->
                    val topic = statements(resource).first()
                    check(TOPIC_GROUP in topic) { "The first statement of $resource is not the topic's." }
                    execute(dataSource, topic.replace(TOPIC_GROUP, GROUP))
                }

                PostgresCheckpointStore(dataSource).list(GROUP).map { it.subscription }.assert()
                    .containsExactlyInAnyOrder(SUBSCRIPTION, "wow.commands")
            }
        }

    @Test
    fun `the published stamp adopts a topic's and an intake's checkpoints of no incarnation under its id, positions kept`(): Unit =
        runBlocking {
            PostgresFixture.isolated("adopt_checkpoints").use { dataSource ->
                earlierStore(dataSource)
                listOf(
                    // As the pre-release kept them (#8064), and the marker a refused node of this version may leave.
                    "INSERT INTO wow_checkpoint VALUES ('$TOPIC_GROUP', '$READER', 0, 3)",
                    "INSERT INTO wow_checkpoint VALUES ('$TOPIC_GROUP', '$READER', 1, 8)",
                    "INSERT INTO wow_checkpoint VALUES ('$TOPIC_GROUP', 'wow.incarnation#$ID', 0, 0)",
                    "INSERT INTO wow_checkpoint VALUES ('$GROUP', 'wow.commands', 0, 4)",
                    "INSERT INTO wow_checkpoint VALUES ('$GROUP', 'wow.ledger.commands', 1, 5)",
                    "INSERT INTO wow_checkpoint VALUES ('other-service/topic:wow.sales.order.state', '$READER', 0, 1)",
                ).forEach { execute(dataSource, it) }
                statements().forEach { execute(dataSource, it) }

                statements(ADOPT).forEach { execute(dataSource, it) }

                val checkpoints = PostgresCheckpointStore(dataSource)
                checkpoints.list(TOPIC_GROUP).map { it.subscription }.assert().containsExactly("wow.incarnation#$ID")
                checkpoints.list("$TOPIC_GROUP#$ID").assert()
                    .containsExactlyInAnyOrder(Checkpoint.of(READER, 0, 3), Checkpoint.of(READER, 1, 8))
                checkpoints.list(GROUP).map { it.subscription }.assert().containsExactly(SUBSCRIPTION)
                checkpoints.list("$GROUP#$COMMANDS").assert().containsExactlyInAnyOrder(
                    Checkpoint.of("wow.commands", 0, 4),
                    Checkpoint.of("wow.ledger.commands", 1, 5),
                )
                checkpoints.load("other-service/topic:wow.sales.order.state", READER, 0).assert().isEqualTo(1L)
                // Read back as a node reads them: the store's load of the groups TopicIncarnations names, as literals
                // (TopicIncarnationsGroupsTest pins the same names on the runtime's side).
                checkpoints.load(STAMPED_TOPIC, READER, 0).assert().isEqualTo(3L)
                checkpoints.load(STAMPED_TOPIC, READER, 1).assert().isEqualTo(8L)
                checkpoints.load(STAMPED_INTAKE, "wow.commands", 0).assert().isEqualTo(4L)
                checkpoints.load(STAMPED_INTAKE, "wow.ledger.commands", 1).assert().isEqualTo(5L)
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

    /** The statements of [resource], `upgrade/lease-group.sql` by default, as an operator runs them: one per `;`. */
    private fun statements(resource: String = STATEMENTS): List<String> =
        checkNotNull(javaClass.classLoader.getResource(resource)) { "$resource is missing." }.readText()
            .split(';').map { it.trim() }.filter { it.isNotEmpty() }

    private fun execute(dataSource: DataSource, sql: String) {
        dataSource.connection.use { connection -> connection.createStatement().use { it.execute(sql) } }
    }

    private companion object {
        const val STATEMENTS = "upgrade/lease-group.sql"
        const val UNNAMED = "upgrade/unnamed-checkpoints.sql"
        const val ADOPT = "upgrade/adopt-checkpoints.sql"
        const val COMMANDS = "Zt3k9JvXQyWmB2c8LwA1Rg"
        const val TOPIC_GROUP = "shop-service/topic:wow.sales.order.state"
        const val KEPT_TOPIC = "shop-service/topic:wow.stock.state"
        const val STAMPED_TOPIC = "shop-service/topic:wow.sales.order.state#qHN7g6eVTvKORde9xAkaOw"
        const val STAMPED_INTAKE = "shop-service/shop#Zt3k9JvXQyWmB2c8LwA1Rg"
        const val KEPT_INTAKE = "shop-service/stock"
        const val READER = "Board.onOrder"
        const val ID = "qHN7g6eVTvKORde9xAkaOw"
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
