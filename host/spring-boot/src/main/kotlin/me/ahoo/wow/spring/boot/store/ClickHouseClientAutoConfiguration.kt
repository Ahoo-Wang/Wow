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

package me.ahoo.wow.spring.boot.store

import com.clickhouse.client.api.Client
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.clickhouse.ClickHouseClients
import me.ahoo.wow.spring.boot.WowAutoConfiguration
import me.ahoo.wow.spring.boot.query.QueryAutoConfiguration
import me.ahoo.wow.spring.boot.transport.PortProviders
import me.ahoo.wow.spring.boot.transport.SinkAutoConfiguration
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionMessage
import org.springframework.boot.autoconfigure.condition.ConditionOutcome
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.SpringBootCondition
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.core.env.Environment
import org.springframework.core.type.AnnotatedTypeMetadata

/**
 * The shared ClickHouse [Client] bean, from `wow.clickhouse.*` alone: when `wow-clickhouse` is on the classpath,
 * `wow.clickhouse.endpoint` is set to a non-blank value, and the application declares no [Client] bean of its own, the
 * host creates one [Client] via [ClickHouseClients.of] (with `operation-timeout` applied) and closes it with the
 * context. Both the ClickHouse Sink and the ClickHouse dataset backend reuse this bean instead of opening separate
 * clients; a [Client] bean alone never starts the Sink (`wow.clickhouse.sink.enabled` still decides).
 *
 * Incubating with `wow-clickhouse`: marked `@ExperimentalWowApi` until the dataset and analytics modules graduate.
 */
@ExperimentalWowApi
@AutoConfiguration(before = [WowAutoConfiguration::class, QueryAutoConfiguration::class, SinkAutoConfiguration::class])
@ConditionalOnClass(name = [CLICKHOUSE_CLIENTS, CLICKHOUSE_CLIENT])
@Conditional(ClickHouseEndpointCondition::class)
class ClickHouseClientAutoConfiguration {
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(Client::class)
    @InternalWowApi
    fun wowClickHouseClient(environment: Environment): Client {
        val settings = PortProviders.bound(
            environment,
            PREFIX,
            listOf(
                ClickHouseClients.ENDPOINT,
                ClickHouseClients.USERNAME,
                ClickHouseClients.PASSWORD,
                ClickHouseClients.OPERATION_TIMEOUT,
            ),
        )
        val client = PortProviders.configured(PREFIX) { ClickHouseClients.of(settings, PREFIX) }
        logger.info { "The host's shared ClickHouse Client is configured from $PREFIX.endpoint." }
        return client
    }

    companion object {
        /** The configuration prefix of ClickHouse settings (`wow.clickhouse`). */
        const val PREFIX: String = "wow.clickhouse"

        private val logger = KotlinLogging.logger {}
    }
}

/** Matches when `wow.clickhouse.endpoint` (or its relaxed environment variable form) is set to a non-blank value. */
internal class ClickHouseEndpointCondition : SpringBootCondition() {
    @OptIn(ExperimentalWowApi::class)
    override fun getMatchOutcome(context: ConditionContext, metadata: AnnotatedTypeMetadata): ConditionOutcome {
        val endpoint = PortProviders.bound(
            context.environment,
            ClickHouseClientAutoConfiguration.PREFIX,
            listOf(ClickHouseClients.ENDPOINT),
        )[ClickHouseClients.ENDPOINT.key]
        val message = ConditionMessage.forCondition("ClickHouse Endpoint")
        return if (!endpoint.isNullOrBlank()) {
            ConditionOutcome.match(message.foundExactly("${ClickHouseClientAutoConfiguration.PREFIX}.endpoint"))
        } else {
            ConditionOutcome.noMatch(message.didNotFind("${ClickHouseClientAutoConfiguration.PREFIX}.endpoint").atAll())
        }
    }
}

/** A class of `wow-clickhouse`, present only when the application has the module. */
internal const val CLICKHOUSE_CLIENTS = "me.ahoo.wow.clickhouse.ClickHouseClients"

/** The ClickHouse client-v2 `Client`, present only when the application has the driver. */
internal const val CLICKHOUSE_CLIENT = "com.clickhouse.client.api.Client"
