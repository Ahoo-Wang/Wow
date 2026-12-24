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

package me.ahoo.wow.spring.boot

import com.mongodb.client.MongoClients
import me.ahoo.test.asserts.assert
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * A node on MongoDB under `ddl: none` (#7545): no collection is looked for as it starts, nor by its events queries'
 * preparation of each type's log collection, so a schema that lacks one type's log collection starts; that type's first append is
 * refused, and does not create the collection without its unique keys.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MongoNoneHostTest {
    private val mongo = WowContainers.newMongo().also { it.start() }

    @AfterAll
    fun close() {
        mongo.stop()
    }

    @Test
    fun `a node under none starts without one type's log collection, and refuses that type's first append`() {
        val sources = listOf(HostTestApp::class.java, MongoClientConfiguration::class.java)
        // The schema as ddl auto makes it, then the account's log collection dropped: a migration that missed it.
        startHost("wow.mongo.database" to DATABASE, "test.mongo.url" to mongo.replicaSetUrl, sources = sources).close()
        MongoClients.create(mongo.replicaSetUrl).use { it.getDatabase(DATABASE).getCollection(ACCOUNT_LOG).drop() }

        val host = startHost(
            "wow.mongo.database" to DATABASE,
            "wow.ddl" to "none",
            "test.mongo.url" to mongo.replicaSetUrl,
            sources = sources,
        )
        try {
            host.post("/bank/account/open-account", """{"owner":"none"}""").status.assert().isNotEqualTo(200)
            MongoClients.create(mongo.replicaSetUrl).use { client ->
                client.getDatabase(DATABASE).listCollectionNames().toList().assert().doesNotContain(ACCOUNT_LOG)
            }
        } finally {
            host.close()
        }
    }

    private companion object {
        const val DATABASE = "host_none"
        const val ACCOUNT_LOG = "wow_log__bank__account"
    }
}
