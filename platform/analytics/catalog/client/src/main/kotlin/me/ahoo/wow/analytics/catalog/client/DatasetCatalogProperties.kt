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

package me.ahoo.wow.analytics.catalog.client

import java.time.Duration

/** The `wow.query.dataset.*` settings of a node's subscription to an analytics catalog. */
internal class DatasetCatalogProperties {
    /**
     * How conflicts between file-declared dataset definitions and catalog-published datasets of the same name are
     * resolved: `file-first` (default), `catalog-first`, or `reject-conflict`.
     */
    var precedence: DatasetPrecedence = DatasetPrecedence.FILE_FIRST

    /** Subscription to an analytics catalog's incremental publication feed (`wow.query.dataset.catalog.*`). */
    var catalog: Catalog = Catalog()

    /** Settings for subscribing to the analytics catalog publication feed (`wow.query.dataset.catalog.*`). */
    class Catalog {
        /** Whether this node subscribes to an analytics catalog's publication feed. */
        var enabled: Boolean = false

        /** Base URL of the analytics catalog service (for example `http://analytics-catalog:8087`). */
        var endpoint: String? = null

        /** Optional application identifier sent as the `app` selector of the publication feed. */
        var app: String? = null

        /** Bounded contexts sent as the `contexts` selector of the publication feed (OR matched). */
        var contexts: MutableList<String> = mutableListOf()

        /** Domain tags sent as the `tags` selector of the publication feed (OR matched). */
        var tags: MutableList<String> = mutableListOf()

        /** Distribution channel requested from the publication feed (`stable` by default). */
        var channel: String = DEFAULT_CHANNEL

        /** How often the subscriber polls the publication feed for incremental updates. */
        var pollInterval: Duration = DEFAULT_POLL_INTERVAL

        /**
         * How often the subscriber runs a full reconciliation without `since` to reconcile missed changes or deleted
         * datasets (incremental polls already emit `RETIRED` withdrawal tombstones for retired, retargeted, or
         * unmapped-channel datasets); `0` makes every poll a full one.
         */
        var reconcileInterval: Duration = DEFAULT_RECONCILE_INTERVAL

        /**
         * Optional disk path prefix for storing the last-known-good publication snapshot atomically for cold-start
         * fallback. Each selection (`endpoint`, `app`, `contexts`, `tags`, and `channel`, with `contexts` and `tags`
         * in their configured order, excluding `headers` and endpoint user info) has its own copy at
         * `<lkg-path>.<digest>`, where `<digest>` is the first 16 hex digits of the selection URL's SHA-256.
         */
        var lkgPath: String? = null

        /** HTTP request timeout for each call to the analytics catalog publication feed. */
        var requestTimeout: Duration = DEFAULT_REQUEST_TIMEOUT

        /** Additional HTTP headers sent on requests to the analytics catalog publication feed. */
        var headers: MutableMap<String, String> = LinkedHashMap()
    }

    companion object {
        const val PREFIX: String = "wow.query.dataset"
        const val CATALOG_PREFIX: String = "$PREFIX.catalog"
        const val DEFAULT_CHANNEL: String = "stable"

        val DEFAULT_POLL_INTERVAL: Duration = Duration.ofSeconds(30)
        val DEFAULT_RECONCILE_INTERVAL: Duration = Duration.ofMinutes(5)
        val DEFAULT_REQUEST_TIMEOUT: Duration = Duration.ofSeconds(10)
    }
}

/** How conflicts between file-declared dataset definitions and catalog-published datasets are resolved. */
internal enum class DatasetPrecedence {
    /** File-declared datasets win; catalog publications of the same name are skipped. */
    FILE_FIRST,

    /** Catalog-published datasets win and replace file-declared datasets of the same name. */
    CATALOG_FIRST,

    /** Duplicate dataset names between files and the catalog are refused. */
    REJECT_CONFLICT,
}
