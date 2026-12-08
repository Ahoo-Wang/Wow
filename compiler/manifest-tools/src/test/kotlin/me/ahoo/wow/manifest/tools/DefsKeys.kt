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

package me.ahoo.wow.manifest.tools

/**
 * The grammar of a key of `$defs`, as Guide › The Manifest and Compatibility gives it: a neutral model name
 * (`shop.cart`, `shop.cart.AddItem`, `view-store.view`, `wow.lifecycle.TransferOwner`), and a parameterized type's
 * arguments' keys in parentheses, joined by commas, an argument nullable where it is used followed by `?`
 * (`shop.cart.Page(shop.cart.Item?)`). Nothing else: no mark of a nullable variant of a type (#7293, #8552).
 */
object DefsKeys {
    private val NAME = Regex("[A-Za-z_][A-Za-z0-9_-]*(?:\\.[A-Za-z_][A-Za-z0-9_-]*)*")

    /** Whether [key] is a key of the grammar. */
    fun isKey(key: String): Boolean = keyEnd(key, 0) == key.length

    /** Where the key that starts at [start] of [text] ends; -1 when none starts there. */
    private fun keyEnd(text: String, start: Int): Int {
        val name = NAME.matchAt(text, start) ?: return -1
        var at = name.range.last + 1
        if (text.getOrNull(at) != '(') return at
        do {
            at = keyEnd(text, at + 1).takeIf { it >= 0 } ?: return -1
            if (text.getOrNull(at) == '?') at++
            val separator = text.getOrNull(at++)
        } while (separator == ',')
        return if (text.getOrNull(at - 1) == ')') at else -1
    }
}
