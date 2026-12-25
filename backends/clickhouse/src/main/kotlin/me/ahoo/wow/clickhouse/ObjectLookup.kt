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

package me.ahoo.wow.clickhouse

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * Three-valued result of looking up a ClickHouse object, distinguishing a listed object ([Present]), a confirmed
 * absent object ([Absent]), and an object the account lacks visibility on ([Hidden], which may or may not exist).
 */
@InternalWowApi
sealed interface ObjectLookup<out T> {
    /** The object was listed in `system.tables` (with decoded metadata [value]). */
    @InternalWowApi
    data class Present<out T>(val value: T) : ObjectLookup<T>

    /** `EXISTS TABLE` confirmed the object (or its database) does not exist. */
    @InternalWowApi
    data object Absent : ObjectLookup<Nothing>

    /** The account lacks visibility to determine whether the object exists (`ACCESS_DENIED` 497 or unlisted after `EXISTS = 1`). */
    @InternalWowApi
    data object Hidden : ObjectLookup<Nothing>
}
