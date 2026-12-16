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

package me.ahoo.wow.spi.log

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The burst concurrency an [EventLog] with [EventLog.appendsAcrossPartitions] absorbs under backlog: an internal
 * capability read by the runtime's append queue so backends with larger connection pools (such as PostgreSQL) can
 * scale concurrent merged [EventLog.appendAll] calls adaptively while small pools and other backends stay at the
 * steady committer count.
 *
 * Internal to Wow: left out of the published SPI ABI until third-party stores ask for it.
 */
@InternalWowApi
interface AppendConcurrency {
    /**
     * The most concurrent merged [EventLog.appendAll] calls this log absorbs under backlog, or `0` when it declares
     * no burst ceiling of its own (the queue stays at its steady committer count).
     */
    val catchUpAppendsInFlight: Int
}
