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

package me.ahoo.wow.spring.boot.http

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.http.bff.FederatedDatasetBffOptions
import me.ahoo.wow.spi.config.configCheck
import java.net.URI
import java.time.Duration
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration

/**
 * Configuration of the single-entry Federated Dataset BFF (`wow.bff.datasets.*`): aggregates `GET /wow/dataset` across
 * multiple upstream Wow services and transparently proxies every request on an upstream's `/wow/dataset` or below it,
 * whatever its method and route, under a single same-origin prefix.
 */
@InternalWowApi
class DatasetBffProperties {
    /**
     * Ordered map of upstream service names to their public HTTP base URLs (for example
     * `wow.bff.datasets.upstreams.ordering=http://ordering:8080`). When two upstreams serve the same dataset name, the
     * upstream listed first wins, of those that answered. `GET /wow/dataset` names each upstream that gave no listing in
     * the member `missing` of its answer, which then has no `ETag`; one that refused the caller (401, 403) is not named.
     * When none lists, it answers the refusal, or `503 wow.peer.unavailable` when none refused the caller. An upstream
     * is a service itself: the paths of another such BFF are not proxied. Leave empty to disable the federated dataset
     * BFF routes.
     */
    var upstreams: MutableMap<String, URI> = LinkedHashMap()

    /**
     * URL path prefix under which upstream dataset routes are proxied (`{prefix}/{upstream}/wow/dataset/...`), starting
     * with `/` and without a trailing `/`.
     */
    var prefix: String = FederatedDatasetBffOptions.DEFAULT_PREFIX

    /** Maximum duration to wait for an upstream dataset directory or proxy response. Positive. */
    var timeout: Duration = FederatedDatasetBffOptions.DEFAULT_TIMEOUT.toJavaDuration()

    /** Maximum duration to wait when establishing a TCP connection to a dataset upstream. Positive. */
    var connectTimeout: Duration = FederatedDatasetBffOptions.DEFAULT_CONNECT_TIMEOUT.toJavaDuration()

    /** Converts these properties into validated [FederatedDatasetBffOptions] when [upstreams] is non-empty. */
    fun toOptions(): FederatedDatasetBffOptions {
        configCheck(
            !timeout.isNegative && !timeout.isZero,
            "$PREFIX.timeout",
            timeout,
            "Set a positive duration, such as 30s.",
        ) { "Dataset BFF timeout must be positive." }
        configCheck(
            !connectTimeout.isNegative && !connectTimeout.isZero,
            "$PREFIX.connect-timeout",
            connectTimeout,
            "Set a positive duration, such as 5s.",
        ) { "Dataset BFF connect timeout must be positive." }
        return FederatedDatasetBffOptions(
            upstreams = upstreams,
            prefix = prefix,
            timeout = timeout.toKotlinDuration(),
            connectTimeout = connectTimeout.toKotlinDuration(),
        )
    }

    @InternalWowApi
    companion object {
        const val PREFIX: String = "wow.bff.datasets"
    }
}
