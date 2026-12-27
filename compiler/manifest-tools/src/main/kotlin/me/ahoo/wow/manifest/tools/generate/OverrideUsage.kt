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

package me.ahoo.wow.manifest.tools.generate

/**
 * Which keys of `wow { schemaOverrides }` one run [applied]: those whose declared schema [DeclaredSchemas] copied into
 * a generated one, and no other.
 *
 * To ask whether a key is declared records nothing, neither in the generation nor in the validation and parity walks.
 * So an override that is looked up where the generator does not write it (of the type of a property that lists its own
 * subtypes, an unboxed or nested value class, a map key, a write-only value-class property, an `@JsonUnwrapped` holder
 * or a platform bean's property) is never taken for applied.
 */
internal class OverrideUsage {
    private val copied = HashSet<String>()

    /** The keys applied so far. */
    val applied: Set<String> get() = copied

    /** Records that the schema declared under [key] was copied into a generated one. */
    fun record(key: String) {
        copied += key
    }
}
