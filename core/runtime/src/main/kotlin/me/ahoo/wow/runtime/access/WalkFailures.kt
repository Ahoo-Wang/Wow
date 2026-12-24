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

package me.ahoo.wow.runtime.access

import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.aggregate.AggregateType

/**
 * What failed in one run of the walks ([AccessWalking.maintain]), by type: a type whose log store is down fails its own
 * part of the run and holds back no other type's, neither its claim nor its walk. The run ends with the first failure
 * ([throwFirst]).
 */
internal class WalkFailures {
    private val failed = LinkedHashMap<AggregateType, Exception>()

    /** Whether no type failed until now. */
    val none: Boolean get() = failed.isEmpty()

    /** Runs [part] on [type], unless it failed in this run already, and keeps its failure. */
    suspend fun attempt(type: AggregateType, part: suspend () -> Unit) {
        if (type in failed) {
            return
        }
        try {
            part()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Thrown once the other types are done ([throwFirst]).
            failure: Exception,
        ) {
            failed[type] = failure
        }
    }

    /** Throws the first failure, when there is one. */
    fun throwFirst() {
        failed.values.firstOrNull()?.let { throw it }
    }
}
