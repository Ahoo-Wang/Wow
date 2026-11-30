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

package me.ahoo.wow.api.query.annotation

import java.util.concurrent.TimeUnit

/**
 * Declares how a field encodes time when its type does not say so, so time conditions and date histograms can use
 * it. Standard time types (`Instant`, `LocalDate`, `OffsetDateTime`, …) need no annotation.
 *
 * - An integer field holds an epoch timestamp in [unit]: `@field:QueryTemporal(unit = TimeUnit.SECONDS)`.
 * - A string field holds a formatted time: `@field:QueryTemporal(pattern = "yyyy-MM-dd HH:mm:ss")`; [unit] then
 *   keeps its default. Such a string is ranged, sorted and filtered by relative time as its text, so only a pattern
 *   that writes its fields from the year down at fixed widths (`yyyy-MM-dd HH:mm:ss`, `yyyyMMdd`) is; any other
 *   (`dd/MM/yyyy`, `HH:mm`) compares by equality only. A time of day is a `LocalTime`.
 *
 * A property also takes it from the members it overrides, a getter of an interface the state implements or a
 * property of its superclass, when it declares none itself: `@get:QueryTemporal` on a read model interface's getter
 * holds for the state's property that overrides it. Two overridden members that declare different ones fail the
 * build, naming both; the property declares its own to say which holds.
 */
@Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class QueryTemporal(
    val unit: TimeUnit = TimeUnit.MILLISECONDS,
    /** A `java.time.format.DateTimeFormatter` pattern; empty, the default, declares an epoch timestamp. */
    val pattern: String = "",
)
