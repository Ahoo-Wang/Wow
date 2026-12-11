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

package com.example.catalog.api.sku

/** Simulates a `:api` command with `validate()` and a companion validator calling `require` (#8839). */
data class CreateSku(val case: String) {
    fun validate() {
        require(false) { "SKU command validation rejected." }
    }

    fun validateComposite() {
        CompositeItemsValidator.validate(emptyList())
    }

    fun failWithCheck() {
        check(false) { "API command check invariant broken." }
    }

    fun failWithError(): Nothing = error("API command unreachable branch.")
}

object CompositeItemsValidator {
    fun validate(items: List<String>) {
        require(items.isNotEmpty()) { "Composite items must not be empty." }
    }
}
