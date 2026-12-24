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

package me.ahoo.wow.query.error

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.manifest.FrameworkErrors

/**
 * The framework error codes of the query side, as the edge answers them:
 *
 * - [MALFORMED] (400): the request body cannot be read as a query;
 * - [INVALID] (400): the query breaks a rule; each violation carries its stable code, such as `UNKNOWN_FIELD`
 *   (`me.ahoo.wow.api.query.QueryErrorCodes`);
 * - [FAILED] (500): a query the caller got right that the server failed to run;
 * - [TIMEOUT] (504, no `Retry-After`): the query ran out of its execution time; running it again would run as long;
 * - [STORAGE_UNAVAILABLE] (503): the storage could not be reached or did not answer in time; the same query may pass
 *   later.
 * - [MIN_VERSION_NOT_REACHED] (409, with `Retry-After`): a state read asked for a version the aggregate has not reached
 *   within its wait ([me.ahoo.wow.api.read.MinVersionNotReachedException]);
 * - [BUSY] (429, with `Retry-After`): the query's store already runs as many queries as its bulkhead allows
 *   ([QueryBulkhead]); the query was not run, and the same query may pass later.
 * - [DATASET_UNAVAILABLE] (409): the dataset or the model is served but cannot be queried now, such as a dataset whose
 *   definition needs revision (7.2b-2), or a snapshot or `events` model whose table was removed or is not seen
 *   ([QueryDatasetUnavailableException]); the problem names the reason, in fixed words.
 * - [OUT_OF_RANGE] (400): a computed value went beyond a double's range, an underflow to zero included, on a backend
 *   that refuses the query for it (PostgreSQL); the other backends answer it as no value, an underflow as 0.
 *
 * They are the codes of [FrameworkErrors], whose table gives each its HTTP status; a caller the query scope does not
 * admit is answered with [FORBIDDEN].
 */
@InternalWowApi
object QueryErrors {
    const val MALFORMED: String = FrameworkCodes.QUERY_MALFORMED
    const val INVALID: String = FrameworkCodes.QUERY_INVALID
    const val FAILED: String = FrameworkCodes.QUERY_FAILED
    const val TIMEOUT: String = FrameworkCodes.QUERY_TIMEOUT
    const val STORAGE_UNAVAILABLE: String = FrameworkCodes.STORAGE_UNAVAILABLE
    const val BUSY: String = FrameworkCodes.QUERY_BUSY

    /** A `single` query that matched no record, whatever its model. */
    const val NOT_FOUND: String = FrameworkCodes.QUERY_NOT_FOUND

    /** A dataset that is not served, or not to the caller. */
    const val DATASET_NOT_FOUND: String = FrameworkCodes.QUERY_DATASET_NOT_FOUND

    /** An aggregation that does not name both a sort and a limit found more groups than its limit. */
    const val TOO_MANY_GROUPS: String = FrameworkCodes.QUERY_TOO_MANY_GROUPS

    /** A computed value went beyond a double's range on a backend that refuses the query for it. */
    const val OUT_OF_RANGE: String = FrameworkCodes.QUERY_OUT_OF_RANGE

    /** A state read of a minimum version the aggregate has not reached. */
    const val MIN_VERSION_NOT_REACHED: String = FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED
    const val DATASET_UNAVAILABLE: String = FrameworkCodes.QUERY_DATASET_UNAVAILABLE

    /** The caller may not run this query. */
    const val FORBIDDEN: String = FrameworkCodes.AUTH_FORBIDDEN
}

/**
 * A query error as the edge answers it: its framework [errorCode] (a `FrameworkCodes.QUERY_*` code, or the code a read
 * authorizer refused with), its [message] and the [violations] of the request, each the rule a rejected request broke
 * and where, as a problem's `violations` carry them.
 */
@WowSpi
interface QueryError {
    /** The framework code the edge answers with. */
    val errorCode: String

    /** The text the caller is answered with: it names what failed without internal detail. */
    val message: String

    /**
     * Where and which rule a rejected request broke: its [Violation.path] (a JSON path, the absolute logical field, `""`
     * for the model, or `body`) and its [Violation.code] (`me.ahoo.wow.api.query.QueryErrorCodes`); empty for a server
     * fault or a refusal of the caller.
     */
    val violations: List<Violation>
        get() = emptyList()
}
