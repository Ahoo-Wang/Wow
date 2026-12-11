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

package me.ahoo.wow.tck.containers

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer

class WowContainersTest {
    @Test
    fun `mongo image tag should match the configured MongoDB 8 release`() {
        WowContainers.MONGO_IMAGE.assert().isEqualTo("mongo:8.0.38")
    }

    @Test
    fun `shared container image tags should be non-blank`() {
        listOf(
            WowContainers.POSTGRES_IMAGE,
            WowContainers.MONGO_IMAGE,
            WowContainers.KAFKA_IMAGE,
            WowContainers.CLICKHOUSE_IMAGE,
            WowContainers.ELASTICSEARCH_IMAGE,
        ).assert().allMatch { it.isNotBlank() && ':' in it }
    }

    @Test
    fun `newKafka should configure startup retries for transient exit 126`() {
        val kafka = WowContainers.newKafka()
        val field = GenericContainer::class.java.getDeclaredField("startupAttempts")
        field.isAccessible = true
        field.getInt(kafka).assert().isEqualTo(3)
    }

    @Test
    fun `formatFailedStartupLogs should format non-empty attempts and keep the tail when truncated`() {
        WowContainers.formatFailedStartupLogs(listOf("", "   ")).assert().isEmpty()

        val formatted =
            WowContainers.formatFailedStartupLogs(
                listOf("sh: 1: /tmp/testcontainers_start.sh: Text file busy", "   ", "attempt 2 error"),
            )
        formatted.assert().contains("Kafka container logs (attempt 1):")
        formatted.assert().contains("Text file busy")
        formatted.assert().contains("Kafka container logs (attempt 2):")
        formatted.assert().contains("attempt 2 error")

        val longLog = "a".repeat(20) + "TAIL_ERROR"
        val truncated = WowContainers.formatFailedStartupLogs(listOf(longLog), maxCharsPerAttempt = 10)
        truncated.assert().contains("...(truncated)")
        truncated.assert().endsWith("TAIL_ERROR")
    }
}
