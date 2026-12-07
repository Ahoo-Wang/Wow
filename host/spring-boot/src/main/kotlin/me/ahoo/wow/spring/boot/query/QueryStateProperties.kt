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

package me.ahoo.wow.spring.boot.query

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.runtime.state.KernelStateReads
import me.ahoo.wow.spring.boot.config.WowPropertiesBinder
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.core.env.Environment
import java.time.Duration
import kotlin.time.toJavaDuration

// A bean of its own, which the node's configuration reads, not a part of QueryProperties, which exists only with the
// query plane (#7318); with it on, the state reads take this one object too.

/**
 * The reads of an aggregate's state at a version or a point in time. The node serves them with the query plane off
 * too, `wow.query.enabled: false` or no query module, and these keys apply to them either way.
 */
@InternalWowApi
class QueryStateProperties {
    /**
     * The most commits a state read at a version or an instant, or a trace, replays from the aggregate's snapshot, or
     * from version 1: the snapshot holds only the latest state, so an older one is replayed from the first version. A
     * state further away is 400 `wow.query.invalid` (`replay-too-long`). It keeps one read from holding the node; raise
     * it where states that far back are read. An aggregate's events are not bounded by it: the events query reads them
     * page by page.
     */
    var maxReplay: Int = KernelStateReads.DEFAULT_MAX_REPLAY

    /**
     * How long a read of `?minVersion=` waits for the aggregate to reach that version; past it the read is 409
     * `wow.query.min-version-not-reached` with the current `version`.
     */
    var minVersionWait: Duration = KernelStateReads.DEFAULT_MIN_VERSION_WAIT.toJavaDuration()

    @InternalWowApi
    companion object {
        const val PREFIX: String = "wow.query.state"

        private val ROOT: ConfigurationPropertyName = ConfigurationPropertyName.of(PREFIX)

        /**
         * The `wow.query.state.*` settings [environment] gives, bound with Spring Boot's conversions alone
         * ([WowPropertiesBinder]).
         */
        fun of(environment: Environment): QueryStateProperties =
            WowPropertiesBinder.bind(environment, ROOT, QueryStateProperties::class.java)
    }
}
