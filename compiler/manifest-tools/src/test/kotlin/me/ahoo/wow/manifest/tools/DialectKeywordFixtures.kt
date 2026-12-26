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

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Negative
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.Size
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.annotation.Summary
import me.ahoo.wow.api.query.annotation.QueryIndex
import me.ahoo.wow.api.query.annotation.QueryText
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
import java.time.LocalTime

/**
 * Fixtures completing the dialect's golden fragments ([SchemaDialectTest]) so every non-document keyword of
 * [me.ahoo.wow.manifest.SchemaDialect] appears in at least one golden fragment (#10368).
 */
enum class CsPriority {
    @Description("Handled after standard items.")
    LOW,

    @Description("Handled ahead of standard items.")
    HIGH,
}

@Summary("Described state")
@Description("Carries title, description, enum descriptions and a default value.")
class CsWords(
    @param:JsonProperty(defaultValue = "ok")
    @field:Summary("Label")
    @field:Description("Short label for display.")
    val label: String = "ok",
    val priority: CsPriority = CsPriority.LOW,
)

class CsBounds(
    @field:Size(min = 1, max = 10)
    val code: String,
    @field:Pattern(regexp = "^[A-Z]{2,8}$")
    val sku: String,
    @field:Size(min = 1, max = 5)
    val tags: List<String>,
    @field:Size(min = 1, max = 4)
    val attrs: Map<String, String>,
    @field:Min(1)
    @field:Max(100)
    val count: Int,
    @field:Positive
    val aboveZero: Int,
    @field:Negative
    val belowZero: Int,
)

class CsComputed(val count: Int) {
    val doubled: Int
        get() = count * 2
}

class CsTextKeySerializer : ValueSerializer<String>() {
    override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
        gen.writeName(value)
    }
}

class CsKeyed(
    @field:JsonSerialize(keyUsing = CsTextKeySerializer::class)
    val entries: Map<String, Int>,
)

@JsonIncludeProperties("name", "oldName")
class CsReading(
    @param:JsonAlias("oldName")
    val name: String,
)

@QueryIndex(name = "by_code", on = "state.code", with = ["lastEventTime"])
class CsSearched(
    val code: String,
    @field:QueryText
    val body: String,
)

/** A value whose schema is supplied by an explicit override carrying keywords no Java annotation emits today. */
class CsCustomSlot(val raw: String)

class CsDeclared(val slot: CsCustomSlot)

/** Carries a bare `@Sensitive` leaf without `@Mask` and a `LocalTime` whose `x-wow-class` affects query ordering. */
class CsMasked(
    @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
    val pin: String,
    val opensAt: LocalTime,
    val note: String,
)
