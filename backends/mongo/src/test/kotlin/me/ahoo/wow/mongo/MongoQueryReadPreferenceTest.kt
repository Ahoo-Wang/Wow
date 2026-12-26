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

package me.ahoo.wow.mongo

import com.mongodb.ReadPreference
import com.mongodb.TaggableReadPreference
import com.mongodb.client.MongoClient
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.spi.store.facet
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.ServiceLoader
import java.util.concurrent.TimeUnit

/**
 * A MongoDB store parses `query-read-preference` when it opens (#9797), naming the option key and accepted values on
 * refusal instead of deferring to the first query.
 */
class MongoQueryReadPreferenceTest {
    private val provider: StoreProvider = ServiceLoader.load(StoreProvider::class.java).first { it.type == "mongo" }

    private fun configOf(value: String?): StoreConfig = StoreConfig.of(
        name = "app",
        type = "mongo",
        options = value?.let { mapOf("query-read-preference" to it) }.orEmpty(),
        resources = StoreResources.of(mapOf<String, Any>("client" to mockk<MongoClient>(relaxed = true))),
    )

    @ParameterizedTest
    @ValueSource(strings = ["secondary_preferred", "bogus", "PRIMARY_PREFERRED"])
    fun `an invalid query-read-preference should be refused at open naming key and accepted values`(value: String) {
        val failure = assertThrows<WowConfigurationException> { provider.open(configOf(value)).close() }
        failure.key.assert().isEqualTo("wow.stores.app.query-read-preference")
        failure.fix.assert().contains("primary", "primaryPreferred", "secondary", "secondaryPreferred", "nearest")
    }

    @Test
    fun `primary query-read-preference should parse without maxStaleness and not report replica`(): Unit = runBlocking {
        val store = provider.open(configOf("primary")) as MongoStore
        try {
            store.queryReadPreference.assert().isEqualTo(ReadPreference.primary())
            checkNotNull(store.facet<StoreQueries>()).readsReplica().assert().isFalse()
        } finally {
            store.close()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["primaryPreferred", "secondary", "secondaryPreferred", "nearest", "SECONDARYPREFERRED"])
    fun `non-primary query-read-preference should bound secondary staleness to 90 seconds and report replica`(
        value: String,
    ): Unit = runBlocking {
        val store = provider.open(configOf(value)) as MongoStore
        try {
            val preference = store.queryReadPreference as TaggableReadPreference
            preference.name.lowercase().assert().isEqualTo(value.lowercase())
            preference.getMaxStaleness(TimeUnit.SECONDS).assert().isEqualTo(90L)
            checkNotNull(store.facet<StoreQueries>()).readsReplica().assert().isTrue()
        } finally {
            store.close()
        }
    }

    @Test
    fun `omitting or blank query-read-preference should leave it null and not report replica`(): Unit = runBlocking {
        listOf(null, " ").forEach { value ->
            val store = provider.open(configOf(value)) as MongoStore
            try {
                store.queryReadPreference.assert().isNull()
                checkNotNull(store.facet<StoreQueries>()).readsReplica().assert().isFalse()
            } finally {
                store.close()
            }
        }
    }
}
