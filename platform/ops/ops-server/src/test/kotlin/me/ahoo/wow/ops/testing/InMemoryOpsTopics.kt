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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.ops.testing

import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.spi.Ddl
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The test's command transport in place of Kafka: the services' records come in on the in-memory `wow.ops.commands`,
 * which the node's intake reads, and the ledger's system commands go out to the owning contexts' in-memory command
 * topics, where the tests read them. Every topic has the log's partitions, as an intake's topic must.
 */
@Configuration(proxyBeanMethods = false)
class InMemoryOpsTopics {
    @Bean
    fun inMemoryTopics(@Value("\${wow.log.partitions:64}") partitions: Int): InMemoryTopics = InMemoryTopics(partitions)

    @Bean
    fun sourceTopics(topics: InMemoryTopics): SourceTopics = SourceTopics.of(topics, producer = topics, intake = true)
}

/** Validated in-memory ops topics with only `wow.ops.commands` and `wow.ops.receipts` pre-created (fresh cluster). */
@Configuration(proxyBeanMethods = false)
class ValidateWithoutStateTopics {
    @Bean
    fun sourceTopics(@Value("\${wow.log.partitions:2}") partitions: Int): SourceTopics {
        val topics = InMemoryTopics(partitions)
        runBlocking { topics.create(mapOf("wow.ops.commands" to partitions, "wow.ops.receipts" to partitions)) }
        return SourceTopics.of(topics, producer = topics, intake = true, admin = topics, ddl = Ddl.VALIDATE)
    }
}

/** Validated in-memory ops topics with legacy `wow.ops.*.state` topics still present (upgraded cluster). */
@Configuration(proxyBeanMethods = false)
class ValidateWithLegacyStateTopics {
    @Bean
    fun sourceTopics(@Value("\${wow.log.partitions:2}") partitions: Int): SourceTopics {
        val topics = InMemoryTopics(partitions)
        runBlocking {
            topics.create(
                mapOf(
                    "wow.ops.commands" to partitions,
                    "wow.ops.receipts" to partitions,
                    "wow.ops.parked.state" to partitions,
                    "wow.ops.topology.state" to partitions,
                ),
            )
        }
        return SourceTopics.of(topics, producer = topics, intake = true, admin = topics, ddl = Ddl.VALIDATE)
    }
}
