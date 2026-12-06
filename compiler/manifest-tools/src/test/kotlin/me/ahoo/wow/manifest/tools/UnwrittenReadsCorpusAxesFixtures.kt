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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonNaming
import tools.jackson.databind.annotation.JsonPOJOBuilder

// The comparison corpus's axes that `UnwrittenReadsCorpusFixtures.kt` does not cross, of UnwrittenReadsCorpusAxesTest:
// a class-level ignoral or inclusion on a built class against on its builder; a rename on each way a value is read; a
// builder's property the built class does not declare.

// A class-level ignoral of `code`, which only the builder reads: on the built class, whose ignorals Jackson's builder
// deserializer does not read, or on the builder, whose it does.

/** The built class ignores `code`, which its builder reads and nothing writes. */
@JsonDeserialize(builder = UcIgnoredOnBuilt.Builder::class)
@JsonIgnoreProperties("code")
class UcIgnoredOnBuilt(val note: String) {
    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private var code: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun withCode(value: String): Builder = apply { code = value }

        fun build(): UcIgnoredOnBuilt = UcIgnoredOnBuilt(note + code.length)
    }
}

/** The builder ignores `code` itself. */
@JsonDeserialize(builder = UcIgnoredOnBuilder.Builder::class)
class UcIgnoredOnBuilder(val note: String) {
    @JsonPOJOBuilder
    @JsonIgnoreProperties("code")
    class Builder {
        private var note: String = ""
        private var code: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun withCode(value: String): Builder = apply { code = value }

        fun build(): UcIgnoredOnBuilder = UcIgnoredOnBuilder(note + code.length)
    }
}

// A value no getter writes, renamed on a builder's property: by `@JsonProperty`, or by the builder's `@JsonNaming`.

@JsonDeserialize(builder = UcRenamedBuilt.Builder::class)
class UcRenamedBuilt(val note: String, private val secret: String?) {
    fun secretLength(): Int = secret?.length ?: 0

    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private var hidden: String? = null

        fun withNote(value: String): Builder = apply { note = value }

        @JsonProperty("code")
        fun withSecretCode(value: String): Builder = apply { hidden = value }

        fun build(): UcRenamedBuilt = UcRenamedBuilt(note, hidden)
    }
}

@JsonDeserialize(builder = UcSnakeBuilt.Builder::class)
class UcSnakeBuilt(val note: String, private val secret: String?) {
    fun secretLength(): Int = secret?.length ?: 0

    @JsonPOJOBuilder
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
    class Builder {
        private var note: String = ""
        private var hidden: String? = null

        fun withNote(value: String): Builder = apply { note = value }

        fun withSecretCode(value: String): Builder = apply { hidden = value }

        fun build(): UcSnakeBuilt = UcSnakeBuilt(note, hidden)
    }
}

// A builder's property the built class does not declare at all. Declared by a private constructor's property:
// `UnwrittenReadsTest.Built`; by a public constructor's private property: `UrInheritedBuilt`.

@JsonDeserialize(builder = UcBuilderOnly.Builder::class)
class UcBuilderOnly(val note: String) {
    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private var code: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun withCode(value: String): Builder = apply { code = value }

        fun build(): UcBuilderOnly = UcBuilderOnly(note + code.length)
    }
}
