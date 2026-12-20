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

package me.ahoo.wow.api.annotation

/**
 * Marks a plain old Kotlin object whose `equals`, `hashCode`, and `toString` implementations are generated at compile
 * time by the Poko Kotlin compiler plugin from its primary constructor properties, without generating `copy` or
 * `componentN` methods.
 *
 * Any of `equals`, `hashCode`, or `toString` that is explicitly overridden on the class is preserved as written.
 *
 * Internal to Wow's own modules with [AnnotationRetention.SOURCE]: the annotation is stripped at compile time, leaves
 * no trace in bytecode or ABI dumps, and adds no runtime or compile dependency on external Poko artifacts.
 */
@InternalWowApi
@Retention(AnnotationRetention.SOURCE)
@Target(AnnotationTarget.CLASS)
annotation class Poko {
    /**
     * Excludes a primary constructor property from the generated `equals`, `hashCode`, and `toString` implementations.
     */
    @InternalWowApi
    @Retention(AnnotationRetention.SOURCE)
    @Target(AnnotationTarget.PROPERTY)
    annotation class Skip

    /**
     * Compares an array or `Any` primary constructor property by its element content instead of reference identity.
     */
    @InternalWowApi
    @Retention(AnnotationRetention.SOURCE)
    @Target(AnnotationTarget.PROPERTY)
    annotation class ReadArrayContent
}
