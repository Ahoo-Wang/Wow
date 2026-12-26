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

package me.ahoo.wow.api.caller

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The kind of credential that authenticated a [Caller]: a person signing in, or a non-human workload such as an API
 * key or a machine token.
 *
 * Read from [Caller.credentialKind] (stored under the standard attribute [Caller.CREDENTIAL_KIND]). This selects lookup
 * or visibility rules (such as skipping per-person member narrowing for a [WORKLOAD] caller) and never grants access by
 * itself, because an identity provider may default credentials without an explicit kind to [WORKLOAD].
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class CredentialKind(val value: String) {
    /** A human user credential (for example, a user sign-in token). */
    PERSON("person"),

    /** A non-human workload credential (for example, an API key or a machine token). */
    WORKLOAD("workload"),
    ;

    companion object {
        /** The [CredentialKind] whose wire [value] equals [value], or `null` when unrecognized. */
        @InternalWowApi
        @JvmStatic
        fun of(value: String): CredentialKind? = entries.firstOrNull { it.value == value }
    }
}
