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

package me.ahoo.wow.query.error

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.read.DatasetName
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/** What the refusal of a query of removed snapshots tells the caller, and what it tells the operator. */
class SnapshotsRemovedRefusalTest {
    private val message = "its snapshots were removed from their store, and are not served until they are filled " +
        "again from the log"

    /** The warnings two refusals of [type] in the store `main` log, each with [unmade]. */
    private fun refusedTwice(type: AggregateType, unmade: String?): List<String> {
        val logger = LoggerFactory.getLogger(QueryDatasetUnavailableException::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            repeat(2) {
                val refused = QueryDatasetUnavailableException.snapshotsRemoved(type, "main", unmade)
                refused.errorCode.assert().isEqualTo(QueryErrors.DATASET_UNAVAILABLE)
                // The caller is told no store and nothing an operator does.
                refused.message.assert().isEqualTo("Dataset [$type] cannot be queried now: $message.")
            }
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }.filter { "[$type]" in it }
    }

    @Test
    fun `where the store makes its tables, raising the generation should be all the operator is asked`() {
        val warned = refusedTwice(AggregateType("removed", "managed"), unmade = null).single()
        warned.assert().contains("[main]", "raise the generation of its snapshot table there (snapshot.generation")
            .doesNotContain("ddl is none")
    }

    @Test
    fun `where the store makes none, the operator should be told what to make, and in which order`() {
        val warned = refusedTwice(AggregateType("removed", "unmanaged"), unmade = "the table wow_x").single()
        warned.assert().contains("[main]", "ddl is none", "raising the generation alone does not bring them back")
        warned.assert().containsSubsequence(
            "Stop every node that serves its queries",
            "create the table wow_x",
            "raise the generation",
            "then start the nodes",
        )
    }

    @Test
    fun `sourceTableMissing omits database and table from public message and logs once at WARN`() {
        val type = DatasetName.of("analytics", "missing_source")
        val logger = LoggerFactory.getLogger(QueryDatasetUnavailableException::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            repeat(2) {
                val refused = QueryDatasetUnavailableException.sourceTableMissing(type, "secret_db", "ds_orders_v1")
                refused.errorCode.assert().isEqualTo(QueryErrors.DATASET_UNAVAILABLE)
                refused.message.assert()
                    .contains("[$type]", "a source table or database it reads from does not exist")
                    .doesNotContain("secret_db", "ds_orders_v1")
            }
        } finally {
            logger.detachAppender(appender)
        }
        val warned = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
            .filter { "[$type]" in it }
        warned.single().assert().contains("[secret_db.ds_orders_v1]")
    }
}
