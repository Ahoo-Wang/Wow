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

package me.ahoo.wow.spring.boot.transport

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spring.boot.node.WowLifecycles
import org.springframework.context.SmartLifecycle

/**
 * Refuses the start while the destination of a Sink is known to be wrong ([PreparableSink.startupRefusal]): the node
 * would otherwise take traffic, and its subscription retry a batch that no retry can write. It asks every Sink at once
 * and names each refused one in one [WowConfigurationException], so an operator mends them all before the next start.
 *
 * A Sink that cannot tell, its destination out of reach or not readable by this account, is only warned of: search is
 * not worth the node, and [SinkPreparationLifecycle] retries it and reports it in the node's health.
 *
 * Its bean depends on [ProvidedSinks] alone. Spring starts the lifecycles a bean depends on before it, whatever their
 * phase, so through [SinkPreparationLifecycle] it would start the preparation it comes before.
 */
@InternalWowApi
class SinkStartupCheck internal constructor(private val targets: List<SinkPreparationTarget>) : SmartLifecycle {
    @Volatile
    private var running = false

    override fun start() {
        val refused = runBlocking(Dispatchers.IO) {
            targets.map { target -> async { refusalOf(target)?.let { target to it } } }.awaitAll()
        }.filterNotNull()
        if (refused.isNotEmpty()) {
            val lines = refused.joinToString("\n") { (target, reason) -> "- ${target.name} (${target.key}): $reason" }
            throw WowConfigurationException(
                key = refused.first().first.key,
                value = null,
                reason = "The destinations of these sinks refuse the start:\n$lines\n",
                fix = "Mend each as its line says, then start the node again.",
            )
        }
        running = true
    }

    private suspend fun refusalOf(target: SinkPreparationTarget): String? = try {
        (target.sink() as? PreparableSink)?.startupRefusal()
    } catch (
        @Suppress("TooGenericExceptionCaught") // Whatever it is, it says nothing of the destination.
        failure: Exception,
    ) {
        currentCoroutineContext().ensureActive()
        logger.warn(failure) {
            "The destination of the sink ${target.name} (${target.key}) could not be checked; the node starts without " +
                "knowing whether it can be written."
        }
        null
    }

    override fun stop() {
        running = false
    }

    override fun isRunning(): Boolean = running

    override fun getPhase(): Int = WowLifecycles.SINK_CHECK_PHASE

    private companion object {
        private val logger = KotlinLogging.logger {}
    }
}
