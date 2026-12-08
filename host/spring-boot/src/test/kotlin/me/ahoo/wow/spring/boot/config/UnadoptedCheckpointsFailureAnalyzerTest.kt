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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.source.UnadoptedCheckpointsException
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationContextException
import org.springframework.core.io.UrlResource
import org.springframework.core.io.support.PropertiesLoaderUtils
import org.springframework.core.io.support.SpringFactoriesLoader

class UnadoptedCheckpointsFailureAnalyzerTest {
    private val failure = UnadoptedCheckpointsException(
        "wow.sales.order.state",
        LeaseGroup.of("board-service", "topic:wow.sales.order.state"),
        "qHN7g6eVTvKORde9xAkaOw",
        listOf(Checkpoint.of("Payout.onOrder", 0, 3), Checkpoint.of("Payout.onOrder", 1, 5)),
    )

    @Test
    fun `a start refused on checkpoints of no incarnation should name the topic, the count and the ways out`() {
        val analysis = UnadoptedCheckpointsFailureAnalyzer()
            .analyze(ApplicationContextException("Failed to start bean 'wowNode'", failure))!!
        analysis.description.assert()
            .startsWith("Wow does not start the subscriptions of wow.sales.order.state: ")
            .contains("2 checkpoints of its subscriptions (Payout.onOrder)")
            .contains("in group board-service/topic:wow.sales.order.state under no incarnation")
        // The ways out in order: adopt under its condition, read from each start, start at the end; and the guide.
        val action = checkNotNull(analysis.action)
        action.assert().isEqualTo(failure.fix).contains("operate/kafka#checkpoints-of-no-incarnation")
        val adopt = action.indexOf("1. adopt them, only if the topic was never created again since and every node")
        adopt.assert().isNotNegative().isLessThan(action.indexOf("2. read from"))
        action.indexOf("2. read from").assert().isLessThan(action.indexOf("3. start at the end"))
        action.assert().contains("wow.subscriptions.[<context>.<name>].start set to end")
        analysis.cause.assert().isSameAs(failure)
        failure.message.assert().isEqualTo("${failure.reason} ${failure.fix}")
    }

    @Test
    fun `a start refused over several groups should name each, for the operator to decide them in one stop`() {
        val intake = UnadoptedCheckpointsException(
            "wow.sales.commands",
            LeaseGroup.of("board-service", "sales"),
            "Zt3k9JvXQyWmB2c8LwA1Rg",
            listOf(Checkpoint.of("wow.commands", 0, 7)),
            intake = true,
        )
        val both = UnadoptedCheckpointsException.of(listOf(failure, intake))
        both.refused.map { it.group.display }.assert()
            .containsExactly("board-service/topic:wow.sales.order.state", "board-service/sales")
        val analysis = UnadoptedCheckpointsFailureAnalyzer()
            .analyze(ApplicationContextException("Failed to start bean 'wowNode'", both))!!
        analysis.description.assert()
            .startsWith("Wow does not start the subscriptions of wow.sales.order.state, wow.sales.commands: ")
            .contains("in group board-service/topic:wow.sales.order.state under no incarnation")
            .contains("1 checkpoints of its subscriptions (wow.commands) are kept in group board-service/sales")
            // Each group's statement inputs, verbatim: the service, the group's name and the stamp's incarnation.
            .contains(
                "statements for a topic take service 'board-service' and group 'topic:wow.sales.order.state', and " +
                    "the stamp's incarnation 'qHN7g6eVTvKORde9xAkaOw'",
            )
            .contains(
                "statements for an intake take service 'board-service' and group 'sales', and the stamp's " +
                    "incarnation 'Zt3k9JvXQyWmB2c8LwA1Rg'",
            )
        analysis.action.assert().isEqualTo(both.fix).contains("one of three ways for each group")
    }

    @Test
    fun `Spring Boot should find the analyzer`() {
        val analyzers = javaClass.classLoader.getResources(SpringFactoriesLoader.FACTORIES_RESOURCE_LOCATION).toList()
            .mapNotNull {
                PropertiesLoaderUtils.loadProperties(UrlResource(it))
                    .getProperty("org.springframework.boot.diagnostics.FailureAnalyzer")
            }
        analyzers.joinToString(",").assert().contains(UnadoptedCheckpointsFailureAnalyzer::class.java.name)
    }
}
