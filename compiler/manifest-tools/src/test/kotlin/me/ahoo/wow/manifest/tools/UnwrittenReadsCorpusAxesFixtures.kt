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

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonNaming
import tools.jackson.databind.annotation.JsonPOJOBuilder

// The comparison corpus's axes that `UnwrittenReadsCorpusFixtures.kt` does not cross, of UnwrittenReadsCorpusAxesTest,
// on a class a builder builds: a class-level ignoral or inclusion on the built class against on its builder, for
// reading and for writing only; a rename on each way a value is read, and below a value read `as` another class; a
// builder's property the built class does not declare; the built class's `@JsonAnySetter` against its builder's. The
// other axes of a value read `as` another class: `UnwrittenReadsCorpusReadAsFixtures.kt`.

// A class-level ignoral or inclusion of `code`, which only the builder reads: on the built class, which Jackson's
// builder deserializer does not read, or on the builder, which it does.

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

/** The built class includes only `note`. */
@JsonDeserialize(builder = UcIncludedOnBuilt.Builder::class)
@JsonIncludeProperties("note")
class UcIncludedOnBuilt(val note: String) {
    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private var code: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun withCode(value: String): Builder = apply { code = value }

        fun build(): UcIncludedOnBuilt = UcIncludedOnBuilt(note + code.length)
    }
}

/** The builder includes only `note`. */
@JsonDeserialize(builder = UcIncludedOnBuilder.Builder::class)
class UcIncludedOnBuilder(val note: String) {
    @JsonPOJOBuilder
    @JsonIncludeProperties("note")
    class Builder {
        private var note: String = ""
        private var code: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun withCode(value: String): Builder = apply { code = value }

        fun build(): UcIncludedOnBuilder = UcIncludedOnBuilder(note + code.length)
    }
}

/** The built class ignores `code` for writing only (`allowSetters`): its builder reads it, and nothing writes it. */
@JsonDeserialize(builder = UcSettersOnBuilt.Builder::class)
@JsonIgnoreProperties(value = ["code"], allowSetters = true)
class UcSettersOnBuilt(val note: String) {
    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private var code: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun withCode(value: String): Builder = apply { code = value }

        fun build(): UcSettersOnBuilt = UcSettersOnBuilt(note + code.length)
    }
}

// A value no getter writes, renamed by `@JsonProperty` or by the class's `@JsonNaming`, on each way it is read: a
// constructor's parameter, a setter, a field, a builder's property.

class UcRenamedParam(val note: String, @param:JsonProperty("code") secretCode: String?) {
    val hasCode: Boolean = secretCode != null
}

class UcRenamedSetter {
    var note: String = ""
    private var secret: String = ""

    @JsonProperty("code")
    fun setSecretCode(value: String) {
        secret = value
    }

    fun secretLength(): Int = secret.length
}

@JsonIgnoreProperties(value = ["code"], allowSetters = true)
class UcRenamedField {
    var note: String = ""

    @field:JsonProperty("code")
    @JvmField
    var secretCode: String = ""
}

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

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
class UcSnakeParam(val note: String, secretCode: String?) {
    val hasCode: Boolean = secretCode != null
}

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
class UcSnakeSetter {
    var note: String = ""
    private var secret: String = ""

    fun setSecretCode(value: String) {
        secret = value
    }

    fun secretLength(): Int = secret.length
}

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonIgnoreProperties(value = ["secret_code"], allowSetters = true)
class UcSnakeField {
    var note: String = ""

    @JvmField
    var secretCode: String = ""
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

/** The built class writes no `code` (its getter of that name is write-only), and its builder reads `code`. */
@JsonDeserialize(builder = UcRenamedOnBuilt.Builder::class)
class UcRenamedOnBuilt(val note: String, @get:JsonProperty("code", access = WRITE_ONLY) val secretCode: String) {
    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private var code: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun withCode(value: String): Builder = apply { code = value }

        fun build(): UcRenamedOnBuilt = UcRenamedOnBuilt(note, code)
    }
}

// The same below a value read `as` another class, which reads the declared type's setter under another name (`code`):
// the type's own ignoral of that name, which the class read as's own ignorals replace; and a creator property no member
// reads, which the class read as's own value instantiator builds.

/** The class read as reads the declared type's setter under another name. */
@JsonDeserialize(`as` = UcRenamedPinImpl::class)
abstract class UcRenamedPin {
    private var secret: String = ""

    open fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length
}

class UcRenamedPinImpl : UcRenamedPin() {
    @JsonProperty("code")
    override fun setPin(value: String) = super.setPin(value)
}

class UcHoldsRenamedPin(val sku: String, val held: UcRenamedPin)

/** The same, the declared type ignoring `code`, which the class read as reads, its own ignoral replacing the type's. */
@JsonDeserialize(`as` = UcIgnoredPinImpl::class)
@JsonIgnoreProperties("code")
abstract class UcIgnoredPin {
    private var secret: String = ""

    open fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length
}

@JsonIgnoreProperties("number")
class UcIgnoredPinImpl : UcIgnoredPin() {
    @JsonProperty("code")
    override fun setPin(value: String) = super.setPin(value)
}

class UcHoldsIgnoredPin(val sku: String, val held: UcIgnoredPin)

/** The declared type's creator reads `extra`, which no getter writes, and so does the class read as's instantiator. */
class UcHoldsJavaInstantiated(val sku: String, val held: UcJavaInstantiatedHeld)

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

// A builder-built class's `@JsonAnySetter`: on the class only, which Jackson's builder deserializer never hands an
// entry, on both. On the builder only: `UrBag`.

@JsonDeserialize(builder = UcBuiltOwnBag.Builder::class)
class UcBuiltOwnBag(val note: String) {
    private val rest = HashMap<String, Any?>()

    @JsonAnySetter
    fun put(key: String, value: Any?) {
        rest[key] = value
    }

    fun restSize(): Int = rest.size

    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun build(): UcBuiltOwnBag = UcBuiltOwnBag(note)
    }
}

@JsonDeserialize(builder = UcBuiltBothBags.Builder::class)
class UcBuiltBothBags(val note: String) {
    @JsonAnySetter
    fun put(@Suppress("UNUSED_PARAMETER") key: String, @Suppress("UNUSED_PARAMETER") value: Any?) = Unit

    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private val rest = HashMap<String, Any?>()

        fun withNote(value: String): Builder = apply { note = value }

        @JsonAnySetter
        fun put(key: String, value: Any?) {
            rest[key] = value
        }

        fun build(): UcBuiltBothBags = UcBuiltBothBags(note + rest.size)
    }
}
