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

package me.ahoo.wow.cosid

import me.ahoo.cosid.runtime.CosIdRuntime
import me.ahoo.wow.api.annotation.InternalWowApi
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.SearchStrategy
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.Environment

/**
 * Gives the Wow host CosId's aggregate id generators when the application runs CosId (it has CosId's
 * [CosIdRuntime] bean, which CosId's starter starts from `cosid.*`). This module lists it in
 * `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`; its ordering (after CosId's
 * auto-configuration, before the host's `WowAutoConfiguration`) is in
 * `META-INF/spring-autoconfigure-metadata.properties`.
 *
 * [CosIdAggregateIdGenerator] is the host's `wowAggregateIdGenerator`, unless the application has a bean of that name:
 * the generator of every aggregate type that `wow.aggregates.*.id-generator` does not name, CosId's generator named
 * after the aggregate, else `wow.cosid.aggregate-generator`. As an [me.ahoo.wow.spi.id.AggregateIdGeneratorSource] it
 * lets `id-generator` name CosId's generators. The node's own ids (request, command, wait ids) stay the host's (UUIDv7)
 * and are never CosId's: a CosId id is unique only within its namespace, and request ids from several services meet in
 * one context's idempotency key.
 */
@Configuration(proxyBeanMethods = false)
class WowCosIdAutoConfiguration {
    @Bean(AGGREGATE_ID_GENERATOR)
    @ConditionalOnBean(CosIdRuntime::class, search = SearchStrategy.CURRENT)
    @ConditionalOnMissingBean(name = [AGGREGATE_ID_GENERATOR])
    @InternalWowApi
    fun wowCosIdAggregateIdGenerator(runtime: CosIdRuntime, environment: Environment): CosIdAggregateIdGenerator =
        CosIdAggregateIdGenerator(runtime, aggregateGeneratorOf(environment))

    companion object {
        /** The key of the CosId generator of the aggregate types that have none of their own. */
        const val AGGREGATE_GENERATOR: String = WowCosIdProperties.AGGREGATE_GENERATOR

        /** The host's bean of the aggregate types no `id-generator` names (`WowAutoConfiguration`'s). */
        const val AGGREGATE_ID_GENERATOR: String = "wowAggregateIdGenerator"

        private val SPELLINGS: List<String> = listOf(
            WowCosIdProperties.AGGREGATE_GENERATOR,
            "wow.cosid.aggregateGenerator",
            "wow.cosid.aggregate_generator",
        )

        /**
         * The CosId generator of the aggregate types that have none of their own: `wow.cosid.aggregate-generator`, in
         * any spelling Spring Boot binds and from the first property source that has it, else [WowCosIdProperties]'
         * default, which a blank value gives too.
         */
        internal fun aggregateGeneratorOf(environment: Environment): String {
            val bound = (environment as? ConfigurableEnvironment)
                ?.let { Binder.get(it).bind(WowCosIdProperties.AGGREGATE_GENERATOR, String::class.java).orElse(null) }
            // Binder asks a non-enumerable source for the kebab-case name only, and takes no plain Environment.
            val configured = bound ?: SPELLINGS.firstNotNullOfOrNull { environment.getProperty(it) }
            return configured?.takeIf { it.isNotBlank() } ?: WowCosIdProperties().aggregateGenerator
        }
    }
}
