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

package me.ahoo.wow.spring.boot.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.config.RetiredConfigurationKey.Shape
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.mock.env.MockEnvironment

/**
 * Verifies the warn-only retired-key list in [ConfigurationKeys] (#10497): keys removed in a 10.x minor (scalar,
 * list, map, and map-entry leaves including dashed entries set via documented legacy environment variables) log a
 * clear warning without failing startup, never print their value, and never loosen unknown typo refusal.
 */
class RetiredConfigurationKeysTest {
    private val retired = RetiredConfigurationKeys(
        listOf(
            RetiredConfigurationKey(
                key = "wow.log.legacy-batch",
                removedIn = "10.1.0",
                replacement = "use wow.log.max-batch",
            ),
            RetiredConfigurationKey(
                key = "wow.log.legacyCamel",
                removedIn = "10.1.0",
            ),
            RetiredConfigurationKey(
                key = "wow.retired-group.knob",
                removedIn = "10.1.0",
            ),
            RetiredConfigurationKey(
                key = "wow.stores.<name>.oldPoolSize",
                removedIn = "10.2.0",
            ),
            RetiredConfigurationKey(
                key = "wow.schedules.<name>.old-stalled-after",
                removedIn = "10.2.0",
            ),
            RetiredConfigurationKey(
                key = "wow.subscriptions.[<context>.<name>].retry.old-jitter",
                removedIn = "10.2.0",
                replacement = "removed without replacement",
            ),
            RetiredConfigurationKey(
                key = "wow.cosec.retired-level.roles",
                removedIn = "10.2.0",
                shape = Shape.LIST,
            ),
            RetiredConfigurationKey(
                key = "wow.query.dataset.catalog.old-headers",
                removedIn = "10.2.0",
                shape = Shape.MAP,
            ),
            RetiredConfigurationKey(
                key = "wow.bff.datasets.old-upstreams.<name>",
                removedIn = "10.2.0",
            ),
            RetiredConfigurationKey(
                key = "wow.retiredMap.<name>.old-knob",
                removedIn = "10.2.0",
            ),
        ),
    )

    private val keys = ConfigurationKeys.of(javaClass.classLoader, retired = retired)

    private fun environment(vararg properties: Pair<String, String>) = MockEnvironment().apply {
        properties.forEach { (key, value) -> setProperty(key, value) }
    }

    private fun variables(vararg variables: Pair<String, String>) = MockEnvironment().apply {
        propertySources.addLast(SystemEnvironmentPropertySource("systemEnvironment", mapOf<String, Any>(*variables)))
    }

    private fun captureWarnings(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(ConfigurationKeys::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }
    }

    @Test
    fun `retired exact, relaxed, list, map, and map-leaf keys warn and allow startup without printing values`() {
        val env = environment(
            "wow.log.legacy-batch" to "super-secret-value-1",
            "wow.log.legacyBatch" to "super-secret-value-2",
            "wow.stores.main.old-pool-size" to "16",
            "wow.subscriptions.[shop.order.on].retry.oldJitter" to "5s",
            "wow.cosec.retired-level.roles[0]" to "admin",
            "wow.query.dataset.catalog.old-headers.Authorization" to "super-secret-token",
            "wow.bff.datasets.old-upstreams.sales" to "http://sales:8080",
        )
        keys.unknown(env).assert().isEmpty()
        keys.refused(env).assert().isEmpty()
        keys.retired(env).assert().containsExactlyInAnyOrder(
            "wow.log.legacy-batch",
            "wow.log.legacyBatch",
            "wow.stores.main.old-pool-size",
            "wow.subscriptions.[shop.order.on].retry.oldJitter",
            "wow.cosec.retired-level.roles[0]",
            "wow.query.dataset.catalog.old-headers.Authorization",
            "wow.bff.datasets.old-upstreams.sales",
        )

        val warnings = captureWarnings { keys.check(env) }
        warnings.assert().hasSize(1)
        val message = warnings.single().formattedMessage
        message.assert().contains(
            "wow.log.legacy-batch (retired in 10.1.0; use wow.log.max-batch)",
            "wow.stores.main.old-pool-size (retired in 10.2.0)",
            "wow.subscriptions.[shop.order.on].retry.oldJitter (retired in 10.2.0; removed without replacement)",
            "wow.cosec.retired-level.roles[0] (retired in 10.2.0)",
            "wow.query.dataset.catalog.old-headers.Authorization (retired in 10.2.0)",
            "wow.bff.datasets.old-upstreams.sales (retired in 10.2.0)",
        )
        message.assert().doesNotContain("super-secret-value", "super-secret-token")
    }

    @Test
    fun `retired environment variables including legacy list, map, and dashed map entries warn and allow startup`() {
        val env = environment(
            "wow.stores.main-store.type" to "postgres",
            // Only the retired key is present in the file for nightly-report and my-entry (no live sibling key).
            "wow.schedules.nightly-report.old-stalled-after" to "30m",
            "wow.retired-map.my-entry.old-knob" to "1",
        ).apply {
            propertySources.addLast(
                SystemEnvironmentPropertySource(
                    "systemEnvironment",
                    mapOf<String, Any>(
                        "WOW_LOG_LEGACY_BATCH" to "32",
                        "WOW_LOG_LEGACY_CAMEL" to "1",
                        "WOW_RETIREDGROUP_KNOB" to "true",
                        "WOW_STORES_MAIN_OLDPOOLSIZE" to "8",
                        "WOW_STORES_MAIN_STORE_OLD_POOL_SIZE" to "12",
                        "WOW_SCHEDULES_NIGHTLY_REPORT_OLD_STALLED_AFTER" to "2h",
                        "WOW_RETIRED_MAP_MY_ENTRY_OLD_KNOB" to "2",
                        "WOW_COSEC_RETIRED_LEVEL_ROLES_0" to "auditor",
                        "WOW_COSEC_RETIREDLEVEL_ROLES_1" to "operator",
                        "WOW_QUERY_DATASET_CATALOG_OLD_HEADERS_X_API_KEY" to "secret-header",
                    ),
                ),
            )
        }
        keys.unknown(env).assert().isEmpty()
        keys.refused(env).assert().isEmpty()
        keys.retired(env).assert().containsExactlyInAnyOrder(
            "wow.schedules.nightly-report.old-stalled-after",
            "wow.retired-map.my-entry.old-knob",
            "WOW_LOG_LEGACY_BATCH",
            "WOW_LOG_LEGACY_CAMEL",
            "WOW_RETIREDGROUP_KNOB",
            "WOW_STORES_MAIN_OLDPOOLSIZE",
            "WOW_STORES_MAIN_STORE_OLD_POOL_SIZE",
            "WOW_SCHEDULES_NIGHTLY_REPORT_OLD_STALLED_AFTER",
            "WOW_RETIRED_MAP_MY_ENTRY_OLD_KNOB",
            "WOW_COSEC_RETIRED_LEVEL_ROLES_0",
            "WOW_COSEC_RETIREDLEVEL_ROLES_1",
            "WOW_QUERY_DATASET_CATALOG_OLD_HEADERS_X_API_KEY",
        )

        val warnings = captureWarnings { keys.check(env) }
        warnings.assert().hasSize(1)
        warnings.single().formattedMessage.assert().contains(
            "WOW_LOG_LEGACY_CAMEL (retired in 10.1.0)",
            "WOW_STORES_MAIN_STORE_OLD_POOL_SIZE (retired in 10.2.0)",
            "WOW_SCHEDULES_NIGHTLY_REPORT_OLD_STALLED_AFTER (retired in 10.2.0)",
            "WOW_RETIRED_MAP_MY_ENTRY_OLD_KNOB (retired in 10.2.0)",
            "WOW_COSEC_RETIRED_LEVEL_ROLES_0 (retired in 10.2.0)",
            "WOW_QUERY_DATASET_CATALOG_OLD_HEADERS_X_API_KEY (retired in 10.2.0)",
        )
        warnings.single().formattedMessage.assert().doesNotContain("secret-header")
    }

    @Test
    fun `typos, sub-keys of scalar keys, and short map prefixes still refuse`() {
        val env = environment(
            "wow.retired-map.alpha" to "oops",
            "wow.log.legacy-batch" to "16",
            "wow.log.legacy-btach" to "16",
            "wow.log.legacy-batch.extra" to "16",
            "wow.log.legacy-batch[extra]" to "16",
            "wow.log.legacy-batch[0]" to "16",
            "wow.stores.main.old-pool-sz" to "8",
            "wow.cosec.retired-level.roles[nonnumeric]" to "admin",
            "wow.cosec.other-level.roles[0]" to "admin",
        )
        val expectedUnknown = arrayOf(
            "wow.retired-map.alpha",
            "wow.log.legacy-btach",
            "wow.log.legacy-batch.extra",
            "wow.log.legacy-batch[extra]",
            "wow.log.legacy-batch[0]",
            "wow.stores.main.old-pool-sz",
            "wow.cosec.retired-level.roles[nonnumeric]",
            "wow.cosec.other-level.roles[0]",
        )
        keys.retired(env).assert().containsExactly("wow.log.legacy-batch")
        keys.unknown(env).assert().containsExactlyInAnyOrder(*expectedUnknown)

        lateinit var failure: WowConfigurationException
        val warnings = captureWarnings {
            failure = assertThrows<WowConfigurationException> { keys.check(env) }
        }
        warnings.assert().hasSize(1)
        warnings.single().formattedMessage.assert().contains("wow.log.legacy-batch")
        failure.message.assert().contains(*expectedUnknown)
        failure.message.assert().doesNotContain("wow.log.legacy-batch (")
    }

    @Test
    fun `map entry environment variables refuse without a matching defined entry`() {
        val mismatched = environment(
            "wow.stores.main-store.type" to "postgres",
            "wow.subscriptions.[shop.order.on].start" to "earliest",
        ).apply {
            propertySources.addLast(
                SystemEnvironmentPropertySource(
                    "systemEnvironment",
                    mapOf<String, Any>(
                        "WOW_STORES_MAIN_STORE_OLD_POOL_TYPO" to "12",
                        "WOW_SUBSCRIPTIONS_SHOP_ORDER_ON_RETRY_OLD_JITTER" to "5s",
                    ),
                ),
            )
        }
        keys.unknown(mismatched).assert().containsExactlyInAnyOrder(
            "WOW_STORES_MAIN_STORE_OLD_POOL_TYPO",
            "WOW_SUBSCRIPTIONS_SHOP_ORDER_ON_RETRY_OLD_JITTER",
        )
        assertThrows<WowConfigurationException> { keys.check(mismatched) }

        // Without wow.stores.main-store defined, WOW_STORES_MAIN_STORE_OLD_POOL_SIZE is still refused as unknown.
        val undefinedEntry = variables("WOW_STORES_MAIN_STORE_OLD_POOL_SIZE" to "12")
        keys.unknown(undefinedEntry).assert().containsExactly("WOW_STORES_MAIN_STORE_OLD_POOL_SIZE")
        assertThrows<WowConfigurationException> { keys.check(undefinedEntry) }
    }

    @Test
    fun `retired registry validates entries and defaults empty in 10_0_0`() {
        RetiredConfigurationKeys.DEFAULT.entries.assert().isEmpty()
        RetiredConfigurationKeys.DEFAULT.formatWarning(emptyList()).assert().isNull()
        val defaultKeys = ConfigurationKeys.of(javaClass.classLoader)
        val env = environment("wow.log.legacy-batch" to "16")
        defaultKeys.retired(env).assert().isEmpty()
        defaultKeys.unknown(env).assert().containsExactly("wow.log.legacy-batch")
        RetiredConfigurationKeys.DEFAULT.match(
            env.propertySources.first() as org.springframework.core.env.EnumerablePropertySource<*>,
            "wow.log.legacy-batch",
            emptyMap(),
        ).assert().isNull()
        captureWarnings { keys.check(MockEnvironment()) }.assert().isEmpty()

        assertThrows<IllegalArgumentException> {
            RetiredConfigurationKey("spring.foo", "10.1.0")
        }
        assertThrows<IllegalArgumentException> {
            RetiredConfigurationKey("wow.", "10.1.0")
        }
        assertThrows<IllegalArgumentException> {
            RetiredConfigurationKey("wow.foo.bar", "   ")
        }
        assertThrows<IllegalArgumentException> {
            RetiredConfigurationKeys(listOf(RetiredConfigurationKey("wow..", "10.1.0")))
        }
        assertThrows<IllegalArgumentException> {
            RetiredConfigurationKeys(listOf(RetiredConfigurationKey("wow.stores.<name>.", "10.1.0")))
        }
        assertThrows<IllegalArgumentException> {
            RetiredConfigurationKeys(
                listOf(
                    RetiredConfigurationKey("wow.foo.bar", "10.1.0"),
                    RetiredConfigurationKey("wow.foo.bar", "10.2.0"),
                ),
            )
        }
        assertThrows<IllegalArgumentException> {
            RetiredConfigurationKeys(listOf(RetiredConfigurationKey("wow.a.<x>.<y>.z", "10.1.0")))
        }
        assertThrows<IllegalArgumentException> {
            RetiredConfigurationKeys(listOf(RetiredConfigurationKey("wow.<name>.bar", "10.1.0")))
        }
    }
}
