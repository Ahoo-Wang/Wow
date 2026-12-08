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

package me.ahoo.wow.migrate

import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.exc.UnrecognizedPropertyException
import tools.jackson.databind.json.JsonMapper

/**
 * How the tool reads what it stores and what it is given (the migration map, the checkpoints, the imported keys):
 * strictly. A property it does not know, or one written twice, fails the read, so an older tool refuses what a newer
 * one wrote instead of dropping it when it writes the file again (#8548).
 */
internal object MigrationJson {
    val strict: JsonMapper = WowJson.builder()
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build()

    /**
     * [text], one of the tool's own stored [what], read as [type]; a property this version does not know refuses the
     * run, naming the property and the newer tool that wrote it, and so does anything else that does not read (a
     * shape no version writes now), naming why without its values ([FailureReasons]).
     */
    fun <T> stored(text: String, type: Class<T>, what: String): T = try {
        strict.readValue(text, type)
    } catch (unknown: UnrecognizedPropertyException) {
        val path = unknown.path.joinToString(".") { it.propertyName ?: "[${it.index}]" }
        throw MigrationException(
            "$what holds \"$path\", which this version of migrate-data does not know: a newer version wrote it. " +
                "Run that version; this one would drop what it does not know when it writes them again.",
        )
    } catch (failure: JacksonException) {
        val reason = FailureReasons.DEFAULT.reasonOf(failure)
        throw MigrationException("$what does not read as this version of migrate-data writes it: $reason")
    }
}
