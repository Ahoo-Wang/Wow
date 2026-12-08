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

import com.mongodb.MongoSocketReadTimeoutException
import com.mongodb.ReadPreference
import com.mongodb.ServerAddress
import com.mongodb.WriteConcern
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.store.StoreConfig
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class MongoStoreProbeTest {
    private fun store(client: MongoClient, timeout: kotlin.time.Duration = 2.seconds): MongoStore =
        MongoStore(StoreConfig.of("primary", "mongo"), client, "wow", operationTimeout = timeout)

    private fun boundedDatabase(client: MongoClient, bounded: MongoDatabase): MongoDatabase {
        val raw = mockk<MongoDatabase>()
        every { client.getDatabase("wow") } returns raw
        every { raw.withWriteConcern(WriteConcern.MAJORITY) } returns raw
        every { raw.withReadPreference(ReadPreference.primary()) } returns raw
        every { raw.withTimeout(any(), TimeUnit.MILLISECONDS) } returns bounded
        return raw
    }

    @Test
    fun `probe bounds ping with operationTimeout and translates transient MongoException`(): Unit = runBlocking {
        val client = mockk<MongoClient>()
        val bounded = mockk<MongoDatabase>()
        val raw = boundedDatabase(client, bounded)
        every { bounded.runCommand(Document("ping", 1)) } returns Document("ok", 1.0)

        val store = store(client, timeout = 3.seconds)
        store.durable.assert().isTrue()
        store.probe()
        verify(exactly = 1) { raw.withTimeout(3000L, TimeUnit.MILLISECONDS) }
        verify(exactly = 1) { bounded.runCommand(Document("ping", 1)) }

        val timeoutFailure = MongoSocketReadTimeoutException(
            "timed out",
            ServerAddress("localhost", 27017),
            IOException("socket read timed out"),
        )
        every { bounded.runCommand(Document("ping", 1)) } throws timeoutFailure
        val thrown = assertThrows<StorageUnavailableException> {
            runBlocking { store(client, timeout = 3.seconds).probe() }
        }
        causesOf(thrown).any { it === timeoutFailure }.assert().isTrue()
    }

    @Test
    fun `probe interrupts blocking ping when caller times out`(): Unit = runBlocking {
        val client = mockk<MongoClient>()
        val bounded = mockk<MongoDatabase>()
        boundedDatabase(client, bounded)
        val entered = CompletableDeferred<Unit>()
        val interrupted = CountDownLatch(1)
        every { bounded.runCommand(Document("ping", 1)) } answers {
            entered.complete(Unit)
            try {
                Thread.sleep(10_000)
                Document("ok", 1.0)
            } catch (ex: InterruptedException) {
                interrupted.countDown()
                throw ex
            }
        }

        val result = withTimeoutOrNull(100.milliseconds) {
            store(client).probe()
            true
        }
        result.assert().isNull()
        entered.await()
        interrupted.await(2, TimeUnit.SECONDS).assert().isTrue()
    }
}
