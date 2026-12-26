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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.mock.env.MockEnvironment

/**
 * Verifies the warn-only retired-key list in [ConfigurationKeys] (#10497): keys removed in a 10.x minor log a clear
 * warning without failing startup, never print their value, and never loosen unknown typo refusal.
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
                key = "wow.retired-group.knob",
                removedIn = "10.1.0",
            ),
            RetiredConfigurationKey(
                key = "wow.stores.<name>.old-pool-size",
                removedIn = "10.2.0",
            ),
            RetiredConfigurationKey(
                key = "wow.subscriptions.[<context>.<name>].retry.old-jitter",
                removedIn = "10.2.0",
                replacement = "removed without replacement",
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
    fun `retired exact, relaxed, indexed and map keys warn and allow startup without printing values`() {
        val env = environment(
            "wow.log.legacy-batch" to "super-secret-value-1",
            "wow.log.legacyBatch" to "super-secret-value-2",
            "wow.log.legacy-batch[0]" to "super-secret-value-3",
            "wow.stores.main.old-pool-size" to "16",
            "wow.subscriptions.[shop.order.on].retry.oldJitter" to "5s",
        )
        keys.unknown(env).assert().isEmpty()
        keys.refused(env).assert().isEmpty()
        keys.retired(env).assert().containsExactlyInAnyOrder(
            "wow.log.legacy-batch",
            "wow.log.legacyBatch",
            "wow.log.legacy-batch[0]",
            "wow.stores.main.old-pool-size",
            "wow.subscriptions.[shop.order.on].retry.oldJitter",
        )

        val warnings = captureWarnings { keys.check(env) }
        warnings.assert().hasSize(1)
        val message = warnings.single().formattedMessage
        message.assert().contains(
            "wow.log.legacy-batch (retired in 10.1.0; use wow.log.max-batch)",
            "wow.stores.main.old-pool-size (retired in 10.2.0)",
            "wow.subscriptions.[shop.order.on].retry.oldJitter (retired in 10.2.0; removed without replacement)",
        )
        message.assert().doesNotContain("super-secret-value")
    }

    @Test
    fun `retired environment variables including retired-only groups warn and allow startup`() {
        val env = variables(
            "WOW_LOG_LEGACY_BATCH" to "32",
            "WOW_RETIREDGROUP_KNOB" to "true",
            "WOW_STORES_MAIN_OLDPOOLSIZE" to "8",
        )
        keys.unknown(env).assert().isEmpty()
        keys.refused(env).assert().isEmpty()
        keys.retired(env).assert().containsExactlyInAnyOrder(
            "WOW_LOG_LEGACY_BATCH",
            "WOW_RETIREDGROUP_KNOB",
            "WOW_STORES_MAIN_OLDPOOLSIZE",
        )

        val warnings = captureWarnings { keys.check(env) }
        warnings.assert().hasSize(1)
        warnings.single().formattedMessage.assert().contains(
            "WOW_LOG_LEGACY_BATCH (retired in 10.1.0; use wow.log.max-batch)",
            "WOW_RETIREDGROUP_KNOB (retired in 10.1.0)",
            "WOW_STORES_MAIN_OLDPOOLSIZE (retired in 10.2.0)",
        )
    }

    @Test
    fun `unknown typo keys still refuse startup even alongside retired keys`() {
        val env = environment(
            "wow.log.legacy-batch" to "16",
            "wow.log.legacy-btach" to "16",
            "wow.log.legacy-batch.extra" to "16",
            "wow.stores.main.old-pool-sz" to "8",
        )
        keys.retired(env).assert().containsExactly("wow.log.legacy-batch")
        keys.unknown(env).assert().containsExactlyInAnyOrder(
            "wow.log.legacy-btach",
            "wow.log.legacy-batch.extra",
            "wow.stores.main.old-pool-sz",
        )

        lateinit var failure: WowConfigurationException
        val warnings = captureWarnings {
            failure = assertThrows<WowConfigurationException> { keys.check(env) }
        }
        warnings.assert().hasSize(1)
        warnings.single().formattedMessage.assert().contains("wow.log.legacy-batch")
        failure.message.assert().contains(
            "wow.log.legacy-btach",
            "wow.log.legacy-batch.extra",
            "wow.stores.main.old-pool-sz",
        )
        failure.message.assert().doesNotContain("wow.log.legacy-batch (")
    }

    @Test
    fun `retired registry validates entries and defaults empty in 10_0_0`() {
        RetiredConfigurationKeys.DEFAULT.entries.assert().isEmpty()
        assertThrows<IllegalArgumentException> {
            RetiredConfigurationKey("spring.foo", "10.1.0")
        }
        assertThrows<IllegalArgumentException> {
            RetiredConfigurationKey("wow.foo.bar", "   ")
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
