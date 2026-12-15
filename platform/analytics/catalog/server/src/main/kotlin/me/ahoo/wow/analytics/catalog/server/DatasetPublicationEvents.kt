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

package me.ahoo.wow.analytics.catalog.server

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetPublicationNotifier
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetPublicationSignal
import me.ahoo.wow.spi.json.WowJson
import org.springframework.http.codec.ServerSentEvent
import java.time.Duration

/**
 * In-process broadcast hub for dataset publication change signals, serving `GET /analytics-catalog/publications/events`
 * SSE streams with periodic keep-alive comments and target/channel filtering.
 */
class DatasetPublicationEvents(
    private val heartbeatInterval: Duration = DEFAULT_HEARTBEAT_INTERVAL,
    private val retryDelay: Duration = DEFAULT_RETRY_DELAY,
) : DatasetPublicationNotifier {
    private val shared = MutableSharedFlow<DatasetPublicationSignal>(
        extraBufferCapacity = BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    override suspend fun notify(signal: DatasetPublicationSignal) {
        shared.emit(signal)
    }

    /** Raw live stream of emitted publication signals (for testing and in-process observers). */
    fun stream(): SharedFlow<DatasetPublicationSignal> = shared.asSharedFlow()

    /** Opens an SSE event flow filtered by [channel], [app], [contexts], and [tags], with retry and keep-alive frames. */
    fun subscribe(
        channel: String = DatasetDistribution.STABLE_CHANNEL,
        app: String? = null,
        contexts: Set<String> = emptySet(),
        tags: Set<String> = emptySet(),
    ): Flow<ServerSentEvent<String>> = channelFlow {
        send(ServerSentEvent.builder<String>().retry(retryDelay).comment("connected").build())
        val heartbeat = launch {
            val intervalMs = heartbeatInterval.toMillis().coerceAtLeast(MIN_HEARTBEAT_MS)
            while (isActive) {
                delay(intervalMs)
                send(KEEP_ALIVE)
            }
        }
        try {
            shared.collect { signal ->
                val matchesChannel = channel == ALL_CHANNELS || signal.notification.channel == channel
                val matchesTarget = signal.targets.matches(app = app, contexts = contexts, tags = tags)
                if (matchesChannel && matchesTarget) {
                    val notification = signal.notification
                    val json = WowJson.mapper.writeValueAsString(notification)
                    val eventId = "${notification.name}:${notification.channel}:${notification.catalogVersion}:${notification.status}"
                    send(
                        ServerSentEvent.builder(json)
                            .id(eventId)
                            .event(EVENT_NAME)
                            .build(),
                    )
                }
            }
        } finally {
            heartbeat.cancel()
        }
    }

    companion object {
        const val EVENT_NAME: String = "publication"
        const val ALL_CHANNELS: String = "*"
        private const val BUFFER_CAPACITY: Int = 256
        private const val MIN_HEARTBEAT_MS: Long = 50L

        @JvmField
        val DEFAULT_HEARTBEAT_INTERVAL: Duration = Duration.ofSeconds(15)

        @JvmField
        val DEFAULT_RETRY_DELAY: Duration = Duration.ofSeconds(3)

        private val KEEP_ALIVE: ServerSentEvent<String> =
            ServerSentEvent.builder<String>().comment("keep-alive").build()
    }
}
