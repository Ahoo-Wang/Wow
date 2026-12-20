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

import com.fasterxml.jackson.annotation.JsonClassDescription
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.github.victools.jsonschema.generator.OptionPreset
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder
import com.github.victools.jsonschema.generator.SchemaVersion
import com.github.victools.jsonschema.generator.impl.TypeContextFactory
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.schema.TypeIdContext
import org.junit.jupiter.api.Test

/** [TypeIdContext] finds a type id where Jackson does, and any other annotation where the generator does (#7299). */
class TypeIdContextTest {
    @JsonClassDescription("A shape.")
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Shape {
        sealed interface Round : Shape {
            data class Circle(val radius: Int) : Round
        }
    }

    @Test
    fun `a type id should be found on any supertype, another annotation where the generator finds it`() {
        val config = SchemaGeneratorConfigBuilder(SchemaVersion.DRAFT_2020_12, OptionPreset.PLAIN_JSON).build()
        val context = TypeIdContext(config)
        val generators = TypeContextFactory.createDefaultTypeContext(config)
        val circle = context.resolve(Shape.Round.Circle::class.java)
        context.getTypeWithAnnotation(circle, JsonTypeInfo::class.java)?.erasedType.assert()
            .isEqualTo(Shape::class.java)
        generators.getTypeWithAnnotation(circle, JsonTypeInfo::class.java).assert().isNull()
        context.getTypeWithAnnotation(circle, JsonClassDescription::class.java).assert().isNull()
        generators.getTypeWithAnnotation(circle, JsonClassDescription::class.java).assert().isNull()
    }
}
