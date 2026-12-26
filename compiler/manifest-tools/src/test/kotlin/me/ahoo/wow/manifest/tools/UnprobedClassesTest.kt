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

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.function.Consumer

/** A banner left out when null, in a state the probe cannot build: its code checks the value the probe gives it. */
class WnCoded(val code: UpCode) {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    var banner: String? = null
}

/** A banner left out when null, in a state Wow's JSON cannot write as built: a getter that fails. */
class WnBroken(val id: String = "") {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    var banner: String? = null
    val broken: Int get() = error("never written")
}

/** A banner left out when null, in a state Wow's JSON writes and cannot read back: its creator refuses its code. */
class WnUnreadable(code: String = "") {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    var banner: String? = null
    val code: String get() = "written"

    init {
        require(code.isEmpty()) { "a code is read from nothing: $code" }
    }
}

/** A banner left out when null, in a state the probe builds and Wow's JSON writes. */
class WnPlain(val id: String = "") {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    var banner: String? = null
}

/** A state with no primary constructor, whose count Jackson does not see. */
class WnSecondary {
    val id: String
    private var count: Int = 0

    constructor(@JsonProperty("id") id: String) {
        this.id = id
    }

    fun count(): Int = count
}

/** A state of a value of any type, whose count Jackson does not see. */
class WnGeneric<T>(val value: T) {
    private var count: Int = 0

    fun count(): Int = count
}

/** A class the probe builds as Wow's JSON reads it. */
class WnInner {
    var note: String = ""
}

/** A state whose constructor refuses the values the probe makes of each parameter, and a count Jackson does not see. */
class WnChecked(val code: String, val inner: WnInner, val tag: String?, val size: Int = 1) {
    private var count: Int = 0

    init {
        require(code.startsWith("A")) { "a code starts with A: $code" }
    }

    fun count(): Int = count
}

/**
 * A state's class the snapshot probes cannot round-trip is told to the build, once, with why and that its members'
 * snapshot checks went only as far as the build can tell without a round trip; the warning itself refuses nothing
 * (#9838). A state the probes round-trip is told nothing.
 */
class UnprobedClassesTest {
    @Test
    fun `a state the probe cannot build is told, naming the parameter it has no value of, and builds`() {
        warningsOf(WnCoded::class.java).assert().containsExactly(
            "The build could not probe ${WnCoded::class.java.name} by a snapshot round trip: its constructor's " +
                "parameter code (${UpCode::class.java.name}) has no value the build can make. The checks that a " +
                "snapshot or the event log holds each of its members' values (a member Jackson does not see, one @JsonInclude leaves " +
                "out for some values, one @JsonSetter(nulls) skips) went only as far as the build can tell without one.",
        )
    }

    @Test
    fun `a state Wow's JSON cannot write as built is told, with what the write failed with, and builds`() {
        warningsOf(WnBroken::class.java).single().assert().startsWith(
            "The build could not probe ${WnBroken::class.java.name} by a snapshot round trip: Wow's JSON could not " +
                "write the instance the build made of it (",
        ).contains("never written", "went only as far as the build can tell without one.")
    }

    @Test
    fun `a state the probe cannot build says why, a class with no constructor, no primary one or one refusing its values`() {
        mapOf(
            JavaTransientCount::class.java to "it has no constructor the build can call without arguments",
            WnSecondary::class.java to "it has no primary constructor",
            WnChecked::class.java to "its constructor fails on the values the build makes",
            WnGeneric::class.java to "its constructor's parameter value (T) has no value the build can make",
        ).forEach { (state, reason) ->
            val warnings = mutableListOf<String>()
            UnheldStateMembers.problems("s", state, WrittenModels(), warnings::add)
            warnings.single().assert().describedAs(state.name)
                .startsWith("The build could not probe ${state.name} by a snapshot round trip: $reason")
        }
    }

    @Test
    fun `a class two states hold is told once`() {
        val key = WnCoded::class.java.name
        val fragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf("first", "second").map { name ->
                        AggregateManifest(name = name, state = StateManifest(Manifest.schemaRef(key)))
                    },
                ),
            ),
        )
        val warnings = mutableListOf<String>()

        UnheldStateMembers.problems(fragment, mapOf(key to WnCoded::class.java), WrittenModels(), warnings::add)

        warnings.assert().hasSize(1)
    }

    @Test
    fun `a state Wow's JSON writes and cannot read back is told, with what the read failed with`() {
        warningsOf(WnUnreadable::class.java).single().assert().startsWith(
            "The build could not probe ${WnUnreadable::class.java.name} by a snapshot round trip: Wow's JSON could " +
                "not read back the instance it wrote of it (",
        ).contains("a code is read from nothing")
    }

    @Test
    fun `a state the probes round-trip is told nothing`() {
        warningsOf(WnPlain::class.java).assert().isEmpty()
    }

    @Test
    fun `completing a fragment tells the build's warnings what it could not probe`(@TempDir directory: File) {
        val fragment = File(directory, "fragment.json").also {
            ManifestJson.write(QueryKeywordsTest.fragment(WnCoded::class.java), it)
        }
        val warnings = mutableListOf<String>()

        ManifestTools.completeFragment(fragment, File(directory, "completed.json"), emptyMap(), Consumer(warnings::add))

        warnings.single().assert().startsWith("The build could not probe ${WnCoded::class.java.name}")
    }

    /** What completing a fragment of [state] tells the build, which completes it. */
    private fun warningsOf(state: Class<*>): List<String> {
        val warnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), warnings::add)
            .complete(QueryKeywordsTest.fragment(state))
        return warnings
    }
}
