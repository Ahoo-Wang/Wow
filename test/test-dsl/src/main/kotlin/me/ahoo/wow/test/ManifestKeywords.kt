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

package me.ahoo.wow.test

/**
 * Local subset of `SchemaDialect`'s `x-wow-*` keywords for `:test-dsl`, which builds on `:kernel` alone and does not
 * depend on `:manifest`. Held to `SchemaDialect` by `SchemaKeywordRulesTest`.
 */
internal object ManifestKeywords {
    const val CLASS: String = "x-wow-class"
    const val INDEX: String = "x-wow-index"
    const val SENSITIVE: String = "x-wow-sensitive"
}
