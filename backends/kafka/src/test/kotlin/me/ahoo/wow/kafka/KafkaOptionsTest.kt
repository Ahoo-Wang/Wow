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

package me.ahoo.wow.kafka

import me.ahoo.test.asserts.assert
import org.apache.kafka.clients.producer.ProducerConfig
import org.junit.jupiter.api.Test

/** The options are a plain class (decision D216) that keeps a data class's equality, hash and string. */
class KafkaOptionsTest {
    @Test
    fun `an option equals another with the same fields, and prints them`() {
        valueSemantics(KafkaOptions("k:9092"), KafkaOptions("k:9092"), KafkaOptions("k:9093"))
    }

    @Test
    fun `toString should print property keys only, never secret property values`() {
        val secret = "s3cret-jaas-password"
        val jaas = "org.apache.kafka.common.security.plain.PlainLoginModule password=\"$secret\";"
        val options = KafkaOptions("k:9092", mapOf("sasl.jaas.config" to jaas))
        options.toString().assert()
            .contains("k:9092", "sasl.jaas.config")
            .doesNotContain(secret)
        KafkaOptions("user:$secret@k:9092").toString().assert()
            .contains("(not shown)")
            .doesNotContain(secret)
    }

    @Test
    fun `producerConfig should default batch size to 64 KiB and preserve user overrides`() {
        val defaults = KafkaOptions("k:9092").producerConfig()
        defaults[ProducerConfig.BATCH_SIZE_CONFIG].assert().isEqualTo(KafkaOptions.DEFAULT_BATCH_SIZE)
        defaults[ProducerConfig.BATCH_SIZE_CONFIG].assert().isEqualTo(65_536)

        val overridden = KafkaOptions("k:9092", mapOf(ProducerConfig.BATCH_SIZE_CONFIG to "131072")).producerConfig()
        overridden[ProducerConfig.BATCH_SIZE_CONFIG].assert().isEqualTo("131072")
    }

    private fun valueSemantics(value: Any, same: Any, other: Any) {
        (value == value).assert().isTrue()
        (value == same).assert().isTrue()
        value.hashCode().assert().isEqualTo(same.hashCode())
        (value == other).assert().isFalse()
        (value == value.javaClass.simpleName).assert().isFalse()
        value.toString().assert().startsWith("${value.javaClass.simpleName}(").isEqualTo(same.toString())
    }
}
