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

package me.ahoo.wow.api.read

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.naming.NameRules

/**
 * The name of a dataset: the bounded context that publishes it and its name there, `context.dataset`
 * on the wire. A dataset is a read model of its own, not an aggregate, so it has a name type of its own.
 * Both [context] and [name] follow the model naming rule (a letter, then letters, digits, `_` and `-`),
 * keeping them unambiguous on the wire and safe as URL path segments.
 */
@ExperimentalWowApi
class DatasetName @InternalWowApi constructor(val context: String, val name: String) {
    init {
        NameRules.nameProblem(context)?.let { problem ->
            throw IllegalArgumentException("Dataset context \"$context\" $problem.")
        }
        NameRules.nameProblem(name)?.let { problem ->
            throw IllegalArgumentException("Dataset name \"$name\" $problem.")
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is DatasetName && context == other.context && name == other.name

    override fun hashCode(): Int = 31 * context.hashCode() + name.hashCode()

    override fun toString(): String = "$context.$name"

    companion object {
        /** The dataset [name] of [context]. */
        @JvmStatic
        fun of(context: String, name: String): DatasetName = DatasetName(context, name)

        /** Parses a wire dataset name `{context}.{dataset}` into a [DatasetName]. */
        @JvmStatic
        fun parse(value: String): DatasetName {
            val separator = value.lastIndexOf('.')
            require(separator > 0 && separator < value.length - 1) {
                "Dataset name \"$value\" must be {context}.{dataset}."
            }
            return DatasetName(value.substring(0, separator), value.substring(separator + 1))
        }
    }
}
