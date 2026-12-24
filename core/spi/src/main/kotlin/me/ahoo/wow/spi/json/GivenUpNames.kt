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

package me.ahoo.wow.spi.json

import tools.jackson.databind.BeanDescription
import tools.jackson.databind.DeserializationConfig
import tools.jackson.databind.deser.BeanDeserializerBuilder
import tools.jackson.databind.deser.ValueDeserializerModifier
import tools.jackson.databind.module.SimpleModule

/**
 * Reads a name a class gives up (`@JsonIgnoreProperties("note")`) as one it does not have. Such a name says what becomes
 * of the values an event stored before its class lost the field (#10338), and Jackson leaves it out of every object it
 * reads, a request's as well: a value type that an event and a command share would drop what a caller sends, which is
 * refused without the name. A property the class computes and gives up (`allowGetters`) is one it has: a caller may hand
 * back what it read. So is its type id, which `visible = true` hands to the class, and which it names for having no
 * property of it. A class that takes any name (`@JsonAnySetter`) still leaves out the ones it gives up: it would keep
 * the value a caller sends, and store it, where the read of what is stored leaves it out.
 */
internal object GivenUpNames : ValueDeserializerModifier() {
    val MODULE: SimpleModule = SimpleModule("wow-given-up-names").setDeserializerModifier(this)

    override fun updateBuilder(
        config: DeserializationConfig,
        beanDesc: BeanDescription.Supplier,
        builder: BeanDeserializerBuilder,
    ): BeanDeserializerBuilder {
        val ignored = config.getDefaultPropertyIgnorals(beanDesc.beanClass, beanDesc.classInfo)
            ?.findIgnoredForDeserialization().orEmpty()
        if (ignored.isEmpty() || builder.anySetter != null) return builder
        val typeId = config.annotationIntrospector.findPolymorphicTypeInfo(config, beanDesc.classInfo)
            ?.takeIf { it.idVisible }?.propertyName
        val had = beanDesc.get().findProperties().map { it.name } + listOfNotNull(typeId)
        return Unknown(builder, ignored - had.toSet())
    }

    /** [source] with the ignored [names] no longer known to it. */
    private class Unknown(source: BeanDeserializerBuilder, names: Set<String>) : BeanDeserializerBuilder(source) {
        init {
            _ignorableProps = _ignorableProps?.minus(names)?.let { HashSet(it) }
        }
    }
}
