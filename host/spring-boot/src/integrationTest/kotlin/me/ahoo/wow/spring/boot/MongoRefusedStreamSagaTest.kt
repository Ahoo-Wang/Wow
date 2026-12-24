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

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * A saga that opens another account for each account of [REFUSED]: its owner is beyond MongoDB's document limit, so the
 * log refuses the command's stream for good. An account of any other owner it handles with no command.
 */
@Configuration(proxyBeanMethods = false)
class RefusedStreamSaga {
    val attempts: MutableList<String> = CopyOnWriteArrayList()
    val pauses: MutableList<String> = CopyOnWriteArrayList()

    @Bean(destroyMethod = "close")
    fun mongoClient(environment: Environment): MongoClient =
        MongoClients.create(environment.getRequiredProperty("test.mongo.url"))

    @Bean
    fun pauseRecorder(): Observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is ObservedEvent.PartitionPaused) pauses += "${event.subscription}: ${event.reason}"
        }
    }

    @Bean
    fun refusedStreamSagaFactory(): SubscriptionFactory = SubscriptionBindings(
        mapOf(
            BANK to listOf(
                ProcessorBinding.saga(
                    "RefusedStream",
                    "onOpened",
                    Account::class.java,
                    derives = listOf(OpenAccount::class.java),
                ) { event, _ ->
                    attempts += event.ref.id
                    event.events.filterIsInstance<AccountOpened>().filter { it.owner == REFUSED }.map {
                        CommandRequest.to(
                            event.ref.type.ref(event.ref.tenantId, "${event.ref.id}-derived"),
                            OpenAccount("x".repeat(OVERSIZED)),
                        )
                    }
                },
            ),
        ),
    )

    companion object {
        const val SAGA = "RefusedStream.onOpened"
        const val REFUSED = "refused"

        /** Beyond MongoDB's 16 MiB document limit. */
        const val OVERSIZED = 17 * 1024 * 1024
    }
}

/**
 * A saga's command whose stream MongoDB can never take, on the node that runs the saga (#10878): the saga runs once for
 * its event and its aggregate parks at once as unrecoverable, at the default budget. As many such aggregates as pause a
 * partition pause nothing, and the partition goes on with the next.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MongoRefusedStreamSagaTest {
    private val mongo = WowContainers.newMongo().also { it.start() }
    private val host = startHost(
        "wow.mongo.database" to "refused_stream_test",
        // One partition, so that the failing aggregates are of one: three within 10 s pause it by default.
        "wow.log.partitions" to 1,
        "test.mongo.url" to mongo.replicaSetUrl,
        sources = listOf(HostTestApp::class.java, RefusedStreamSaga::class.java),
    )
    private val saga: RefusedStreamSaga get() = host.context.getBean(RefusedStreamSaga::class.java)

    @AfterAll
    fun close() {
        host.close()
        mongo.stop()
    }

    @Test
    fun `a saga whose command's stream MongoDB refuses for good runs once and parks, and three of them pause nothing`() {
        val refused = (1..FAILING_AGGREGATES).map { openAccount(RefusedStreamSaga.REFUSED) }
        // Parked, all of them, or, as before the refusal was one, paused before any is.
        eventually { parked().size == FAILING_AGGREGATES || saga.pauses.isNotEmpty() }

        saga.pauses.assert().describedAs("the pauses, after the attempts ${saga.attempts}").isEmpty()
        saga.attempts.assert().containsExactlyInAnyOrderElementsOf(refused)
        parked().map { it.ref.id to it.recoverable }.assert()
            .containsExactlyInAnyOrderElementsOf(refused.map { it to Recoverable.UNRECOVERABLE })

        val next = openAccount("another")
        eventually { next in saga.attempts }
        saga.attempts.assert().containsExactlyInAnyOrderElementsOf(refused + next)
        saga.pauses.assert().isEmpty()
    }

    private fun parked() =
        runBlocking { host.node.parked.list(SubscriptionId(BANK, RefusedStreamSaga.SAGA)) }.entries.map { it.entry }

    private fun openAccount(owner: String): String {
        val opened = host.post("/bank/account/open-account", """{"owner":"$owner"}""", COMMITTED)
        opened.status.assert().isEqualTo(200)
        return opened.body!!["ref"]["id"].asString()
    }

    private fun eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + DEADLINE.inWholeNanoseconds
        while (!condition()) {
            check(System.nanoTime() < deadline) {
                "The condition did not hold in time: attempts ${saga.attempts}, pauses ${saga.pauses}, parked ${parked()}."
            }
            Thread.sleep(POLL_MS)
        }
    }

    private companion object {
        /** `wow.subscription.systemic.failing-aggregates`, as it is by default. */
        const val FAILING_AGGREGATES = 3
        const val POLL_MS = 20L
        val DEADLINE = 60.seconds
        val COMMITTED = mapOf(WowHeaders.WAIT to "committed")
    }
}
