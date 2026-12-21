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

import me.ahoo.wow.api.problem.RetryAdvice

/** Path-bearing invariant checks for [ManifestTree.read] before constructing manifest value types (#9824). */
internal object ManifestTreeChecks {
    fun routeParameter(
        path: String,
        name: String,
        location: RouteParameterManifest.Location,
        schema: Map<String, Any?>,
        required: Boolean,
    ): RouteParameterManifest {
        require(location != RouteParameterManifest.Location.PATH || required) {
            "$path.required: path variable $name is always required."
        }
        return RouteParameterManifest(name, location, schema, required)
    }

    fun error(
        path: String,
        code: String,
        status: Int,
        description: String?,
        retry: RetryAdvice,
        retryAfter: Int?,
    ): ErrorManifest {
        require((retry == RetryAdvice.NONE) == (retryAfter == null)) {
            "$path.retryAfter: $code: a Retry-After is given exactly when a retry may get past the error " +
                "($retry, $retryAfter)."
        }
        require(retryAfter == null || retryAfter > 0) {
            "$path.retryAfter: $code: a Retry-After is at least a second."
        }
        return ErrorManifest(code, status, description, retry, retryAfter)
    }

    fun snapshot(path: String?, enabled: Boolean, stateRevision: Int): SnapshotManifest {
        require(stateRevision >= 1) { "${path ?: "snapshot"}.stateRevision: A state revision starts at 1." }
        return SnapshotManifest(enabled, stateRevision)
    }

    fun checkAccessName(path: String, aggregate: String, name: String, seen: MutableSet<String>) {
        AccessAttributeName.problem(name)?.let { throw IllegalArgumentException("$path.name: $it") }
        require(seen.add(name.lowercase())) {
            "$path.name: aggregate $aggregate lists access attribute $name more than once (ignoring case)."
        }
    }
}
