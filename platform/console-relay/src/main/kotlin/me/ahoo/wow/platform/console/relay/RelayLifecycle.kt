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

package me.ahoo.wow.platform.console.relay

import org.springframework.context.SmartLifecycle
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks

/**
 * Restartable shutdown signal for streaming platform relays: stops after Spring Boot's web server
 * (`phase < DEFAULT_PHASE - 2048`) and completes [stopped], causing any still-open upstream relay streams to abort with
 * an error instead of truncating cleanly. Calling [start] after [stop] resets the signal for subsequent streams
 * (supporting pause/resume; a full Spring context stop and restart that shuts down a shared `ReactorResourceFactory`
 * requires bean-managed connectors so Netty resources are refreshed alongside [RelayLifecycle]).
 */
open class RelayLifecycle : SmartLifecycle {
    @Volatile
    private var sink: Sinks.Empty<Void> = Sinks.empty()

    @Volatile
    private var stoppedEmitted: Boolean = false

    @Volatile
    private var running: Boolean = false

    /** Completes empty when the relay lifecycle stops; never completes while running. */
    open val stopped: Mono<Void>
        get() = Mono.defer { sink.asMono() }

    @Synchronized
    override fun start() {
        if (stoppedEmitted) {
            sink = Sinks.empty()
            stoppedEmitted = false
        }
        running = true
    }

    @Synchronized
    override fun stop() {
        running = false
        stoppedEmitted = true
        sink.tryEmitEmpty()
    }

    override fun isRunning(): Boolean = running

    override fun getPhase(): Int = PHASE

    private object Unstoppable : RelayLifecycle() {
        override val stopped: Mono<Void>
            get() = Mono.never()

        override fun start() = Unit
        override fun stop() = Unit
        override fun isRunning(): Boolean = false
    }

    companion object {
        /** Stops after Spring Boot's web server (`DEFAULT_PHASE - 2048`). */
        const val PHASE: Int = SmartLifecycle.DEFAULT_PHASE - 4096

        /** An unstoppable lifecycle for standalone routes outside a Spring context. */
        val NONE: RelayLifecycle = Unstoppable
    }
}
