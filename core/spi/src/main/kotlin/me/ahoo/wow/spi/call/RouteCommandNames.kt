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

package me.ahoo.wow.spi.call

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * Resolves the stable derived name of a command class sent by a service route ([RouteCallRequests], #11094): its
 * first `@Alias` (qualified with the target aggregate type when it has no dot), else its current wire name
 * (`context.aggregate.Command`), matching `CommandIndex.derivedNameOf` and `CommandTypes.derivedNameOf`.
 */
@InternalWowApi
fun interface RouteCommandNames {
    /**
     * The stable derived name of [command] when sent to [type], or to the single aggregate that takes [command] when
     * [type] is null; null when no single aggregate knows [command].
     */
    fun nameOf(type: AggregateType?, command: Class<*>): String?

    @InternalWowApi
    companion object {
        /** Names no command: [RouteCallRequests] falls back to [CommandNamer], system names, and the class name. */
        @JvmField
        val NONE: RouteCommandNames = RouteCommandNames { _, _ -> null }
    }
}
