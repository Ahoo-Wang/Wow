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

import com.github.victools.jsonschema.generator.FieldScope
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.impl.TypeContextFactory
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.Requiredness
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * [Requiredness] fails where Wow's reading answers nothing, naming the class and the property, instead of answering by
 * another rule. No class of the repository or of the rows reaches it: the generator offers only the fields Jackson's
 * description of the class holds, and the reading keeps them (#7728's review). So the field is handed to it described
 * as a class that does not hold it.
 */
class RequirednessTest {
    private fun fieldOf(declaring: Class<*>, name: String, describedAs: Class<*>): FieldScope {
        val context = TypeContextFactory.createDefaultTypeContext()
        val members = context.resolveWithMembers(context.resolve(declaring))
        val field = members.memberFields.single { it.name == name }
        val details = MemberScope.DeclarationDetails(context.resolve(describedAs), members)
        return context.createFieldScope(field, details)
    }

    @Test
    fun `a field Wow's reading holds no property for fails, naming the class and the field`() {
        val requiredness = Requiredness(WrittenModels())
        val kotlinField = fieldOf(Tally::class.java, "label", describedAs = Derived::class.java)
        assertThrows<IllegalStateException> { requiredness.required(kotlinField) }.message.assert()
            .contains("Wow's JSON reads no property of ${Derived::class.java.name} for its field label")
        // A Java field's nullability asks the reading too; a Kotlin field's is its type.
        val javaField = fieldOf(JavaMarkedBean::class.java, "note", describedAs = Derived::class.java)
        assertThrows<IllegalStateException> { requiredness.takesNull(javaField) }.message.assert()
            .contains("Wow's JSON reads no property of ${Derived::class.java.name} for its field note")
    }
}
