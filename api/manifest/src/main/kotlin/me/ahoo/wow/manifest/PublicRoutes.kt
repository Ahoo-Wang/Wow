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

package me.ahoo.wow.manifest

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The paths and query parameter names of the framework's public-port endpoints under `/wow` and of state/trace/dataset
 * reads: the single source of truth shared by the HTTP edge (`WowPaths`, `OpsPaths`), OpenAPI (`WowHttpContract`), and
 * the HTTP client (`HttpQueryApi`, `ManifestPeers`).
 */
@InternalWowApi
object PublicRoutes {
    /** Serves the Manifest the routes were built from. */
    const val MANIFEST: String = "/wow/manifest"

    /** Serves the OpenAPI 3.1 document of the routes. */
    const val OPENAPI: String = "/wow/openapi"

    /** The datasets the caller sees, and the root of each dataset's query route. */
    const val DATASETS: String = "/wow/dataset"

    /** The operator's routes over parked entries. */
    const val OPS_PARKED: String = "/wow/ops/parked"

    /** The operator's read of the node's subscriptions. */
    const val OPS_SUBSCRIPTIONS: String = "/wow/ops/subscriptions"

    /** The operator's route for dropping unplanned query indexes. */
    const val OPS_QUERY_INDEXES: String = "/wow/ops/query-indexes"

    /** The operator's routes for immediately triggering scheduled jobs and timers. */
    const val OPS_SCHEDULES: String = "/wow/ops/schedules"

    /** The query parameter of a state read at a version. */
    const val VERSION_PARAM: String = "version"

    /** The query parameter of a state read as of an ISO-8601 instant. */
    const val AT_PARAM: String = "at"

    /** The query parameter of a state read of at least a version (read your writes). */
    const val MIN_VERSION_PARAM: String = "minVersion"

    /** The query parameter of a trace's first version. */
    const val FROM_PARAM: String = "from"

    /** The query parameter of a trace's last version. */
    const val TO_PARAM: String = "to"

    /** The query parameter of the most commits a trace holds. */
    const val LIMIT_PARAM: String = "limit"

    /** The optional tag filter query parameter of `GET /wow/dataset`. */
    const val TAG_PARAM: String = "tag"
}
