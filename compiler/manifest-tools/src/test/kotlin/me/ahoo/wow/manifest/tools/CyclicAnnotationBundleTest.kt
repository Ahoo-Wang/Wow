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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.UnwrappedMembers
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

@JacksonAnnotationsInside
@CyclicSelf
@Retention(AnnotationRetention.RUNTIME)
annotation class CyclicSelf

@JacksonAnnotationsInside
@CyclicB
@Retention(AnnotationRetention.RUNTIME)
annotation class CyclicA

@JacksonAnnotationsInside
@CyclicA
@Retention(AnnotationRetention.RUNTIME)
annotation class CyclicB

@JacksonAnnotationsInside
@JsonUnwrapped(prefix = "wrapped_")
@Retention(AnnotationRetention.RUNTIME)
annotation class ValidUnwrappedBundle

@JacksonAnnotationsInside
@ValidUnwrappedBundle
@Retention(AnnotationRetention.RUNTIME)
annotation class OuterUnwrappedBundle

@JacksonAnnotationsInside
@JsonUnwrapped(enabled = false)
@Retention(AnnotationRetention.RUNTIME)
annotation class DisabledUnwrappedBundle

data class LoopedFieldState(@field:CyclicSelf val name: String)

data class MutualMethodState(@get:CyclicA val name: String)

@CyclicSelf
data class LoopedClassState(val name: String)

open class LoopedBase(@field:CyclicSelf val baseName: String)

class LoopedSubState(baseName: String, val extra: String) : LoopedBase(baseName)

interface LoopedInterface {
    @get:CyclicA
    val title: String
}

data class LoopedInterfaceState(override val title: String) : LoopedInterface

data class LoopedParamState(@param:CyclicSelf val name: String)

class LoopedMethodParamState(val name: String) {
    fun helper(@CyclicSelf input: String): String = input
}

data class ValidWrappedPart(val code: String)

data class ValidBundledUnwrappedState(
    @get:OuterUnwrappedBundle
    val part: ValidWrappedPart,
    @get:DisabledUnwrappedBundle
    val nested: ValidWrappedPart,
)

/**
 * Cyclic `@JacksonAnnotationsInside` bundles (#7862 item 5): victools' `AnnotationHelper.resolveNestedAnnotations`
 * loops forever without a visited set, so [UnwrappedMembers] walks bundles cycle-safely and refuses cyclic bundles
 * before victools' `JacksonSchemaModule` can hang on them.
 */
class CyclicAnnotationBundleTest {
    @Test
    @Timeout(5, unit = TimeUnit.SECONDS)
    fun `Jackson tolerates cyclic @JacksonAnnotationsInside while schema generation refuses every site without hanging`() {
        // Probe Jackson 3 directly: Jackson's AnnotationCollector guards cycles so write/read complete.
        val json = StateJson.mapper.writeValueAsString(LoopedFieldState("ok"))
        json.assert().isEqualTo("""{"name":"ok"}""")
        StateJson.mapper.readValue(json, LoopedFieldState::class.java).assert().isEqualTo(LoopedFieldState("ok"))

        listOf(
            Triple(LoopedFieldState::class.java, "@CyclicSelf -> @CyclicSelf", LoopedFieldState::class.java.name),
            Triple(
                MutualMethodState::class.java,
                "@CyclicA -> @CyclicB -> @CyclicA",
                MutualMethodState::class.java.name,
            ),
            Triple(LoopedClassState::class.java, "@CyclicSelf -> @CyclicSelf", LoopedClassState::class.java.name),
            Triple(LoopedSubState::class.java, "@CyclicSelf -> @CyclicSelf", LoopedBase::class.java.name),
            Triple(
                LoopedInterfaceState::class.java,
                "@CyclicA -> @CyclicB -> @CyclicA",
                LoopedInterface::class.java.name,
            ),
            Triple(LoopedParamState::class.java, "@CyclicSelf -> @CyclicSelf", LoopedParamState::class.java.name),
            Triple(
                LoopedMethodParamState::class.java,
                "@CyclicSelf -> @CyclicSelf",
                LoopedMethodParamState::class.java.name,
            ),
        ).forEach { (type, cycle, owner) ->
            assertThrownBy<IllegalStateException> {
                SchemaIntrospector(javaClass.classLoader).complete(stateFragment(type))
            }.message().contains(cycle, owner)
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    @Timeout(5, unit = TimeUnit.SECONDS)
    fun `acyclic nested @JacksonAnnotationsInside bundles keep working for enabled and disabled @JsonUnwrapped`() {
        val manifest = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(ValidBundledUnwrappedState::class.java))
        val def = defOf(manifest, ValidBundledUnwrappedState::class.java)
        val allOf = def["allOf"] as List<Map<String, Any?>>
        val unwrappedProps = allOf.single()["properties"] as Map<String, Any?>
        unwrappedProps.keys.assert().containsExactly("wrapped_code")
        val ownProps = def["properties"] as Map<String, Any?>
        ownProps.keys.assert().containsExactly("nested")
    }
}
