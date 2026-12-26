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

package me.ahoo.wow.http.matrix.corpus

/** Writes the Kotlin of a case: its classes of a Kotlin form, and what the classes of every form refer to. */
internal object KotlinEmitter {
    /** What a generated Kotlin file imports, whether or not it uses all of it. */
    val IMPORTS: String = listOf(
        "com.fasterxml.jackson.annotation.JacksonAnnotationsInside",
        "com.fasterxml.jackson.annotation.JsonAnyGetter",
        "com.fasterxml.jackson.annotation.JsonAnySetter",
        "com.fasterxml.jackson.annotation.JsonCreator",
        "com.fasterxml.jackson.annotation.JsonInclude",
        "com.fasterxml.jackson.annotation.JsonProperty",
        "com.fasterxml.jackson.annotation.JsonSubTypes",
        "com.fasterxml.jackson.annotation.JsonTypeInfo",
        "com.fasterxml.jackson.annotation.JsonUnwrapped",
        "com.fasterxml.jackson.annotation.JsonValue",
        "me.ahoo.wow.api.query.annotation.Sensitive",
        "me.ahoo.wow.api.query.annotation.SensitivityLevel",
        "tools.jackson.databind.PropertyNamingStrategies",
        "tools.jackson.databind.annotation.JsonNaming",
    ).joinToString("\n") { "import $it" }

    /** The Kotlin file of [case]'s package. */
    fun sourceOf(case: CorpusCase): String {
        val classes = classesOf(case)
        val own = classes.filterNot { it.form.isJava }.map(::classOf)
        val declarations = supportOf(case) + vaultOf(case, classes) + own
        return (listOf("package ${case.packageName}", IMPORTS) + declarations).joinToString("\n\n", postfix = "\n")
    }

    /** The value types, the annotation classes and the interface with its other subtype that [case] needs. */
    private fun supportOf(case: CorpusCase): List<String> {
        val marked = leavesOf(case).filterNot { it.companion }.map { it.protection }
        return when (case.place) {
            Place.VALUE_TYPE -> marked.map {
                valueTypeOf(it, inline = !case.form.isJava, boxedContainer = case.container != Container.SCALAR)
            }
            Place.META -> marked.map { bundleOf(it, isRequired = isRequiredComponent(case)) }
            else -> emptyList()
        } + listOf(case.poly).filter { it != Poly.NONE }.map(::choiceOf)
    }

    private fun isRequiredComponent(case: CorpusCase): Boolean =
        case.form == Form.JAVA_RECORD && case.omission == Omission.REQUIRED

    /**
     * Kotlin value types use `@JvmInline value class` (bare for unboxed `SCALAR` fields, mangled getters, and
     * synthetic creators; `@get:JsonValue` for boxed `LIST`/`MAP` elements as `SchemaOverrides` expects); Java forms
     * use a `@JsonValue` data class since Java callers cannot invoke Kotlin's mangled inline-class constructors.
     */
    private fun valueTypeOf(protection: Protection, inline: Boolean, boxedContainer: Boolean): String {
        val name = Names.valueTypeOf(protection)
        return if (inline) {
            val member = if (boxedContainer) "@get:JsonValue val text: String" else "val text: String"
            """
                @${MarkTexts.sensitive(protection)}
                @JvmInline
                value class $name($member)
            """.trimIndent()
        } else {
            """
                @${MarkTexts.sensitive(protection)}
                data class $name
                @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
                constructor(@get:JsonValue val text: String)
            """.trimIndent()
        }
    }

    private fun bundleOf(protection: Protection, isRequired: Boolean): String {
        val mark = if (protection == Protection.WRITE_ONLY) {
            val arguments = listOfNotNull(MarkTexts.WRITE_ONLY_ACCESS, MarkTexts.REQUIRED.takeIf { isRequired })
            "@JacksonAnnotationsInside\n@${MarkTexts.jsonProperty(arguments)}"
        } else {
            "@${MarkTexts.of(protection)}"
        }
        return listOf(
            "@Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.VALUE_PARAMETER)",
            "@Retention(AnnotationRetention.RUNTIME)",
            mark,
            "annotation class ${Names.bundleOf(protection)}",
        ).joinToString("\n")
    }

    /** An interface that is not sealed, since a class of the case's Java form is one of its subtypes. */
    private fun choiceOf(poly: Poly): String {
        val include = if (poly == Poly.PROPERTY) "PROPERTY, property = \"kind\"" else "WRAPPER_OBJECT"
        return """
            @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.$include)
            @JsonSubTypes(
                JsonSubTypes.Type(value = ${Names.PART}::class, name = "${CorpusJson.HELD_ID}"),
                JsonSubTypes.Type(value = ${Names.OTHER}::class, name = "other"),
            )
            interface ${Names.CHOICE}

            data class ${Names.OTHER}(val label: String) : ${Names.CHOICE}
        """.trimIndent()
    }

    /** The interface whose getters carry the marks, where the class that overrides them is Kotlin's. */
    private fun vaultOf(case: CorpusCase, classes: List<ClassSpec>): List<String> {
        val overridden = classes.flatMap { it.properties }.filter { it.overrides }
        if (case.form.isJava || overridden.isEmpty()) return emptyList()
        val getters = overridden.joinToString("\n") { property ->
            "    @get:${markOf(property)} val ${property.name}: ${typeOf(property)}"
        }
        return listOf("interface ${Names.VAULT} {\n$getters\n}")
    }

    private fun classOf(spec: ClassSpec): String {
        val naming = if (spec.snakeCase) "@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)\n" else ""
        val supertypes = if (spec.interfaces.isEmpty()) "" else spec.interfaces.joinToString(prefix = " : ")
        return naming + if (spec.form == Form.KOTLIN_DATA) dataClass(spec, supertypes) else bodyClass(spec, supertypes)
    }

    private fun dataClass(spec: ClassSpec, supertypes: String): String {
        val parameters = spec.properties.joinToString("\n") { "    ${declarationOf(it, "val")}," }
        return "data class ${spec.name}(\n$parameters\n)$supertypes"
    }

    private fun bodyClass(spec: ClassSpec, supertypes: String): String {
        val name = spec.name
        val variables = spec.properties.joinToString("\n") { "    ${declarationOf(it, "var")}" }
        val equality = """
            |    private fun values(): List<Any?> = listOf(${spec.properties.joinToString { it.name }})
            |    override fun equals(other: Any?): Boolean = other is $name && other.values() == values()
            |    override fun hashCode(): Int = values().hashCode()
        """.trimMargin()
        return "class $name$supertypes {\n$variables\n\n$equality\n}"
    }

    private fun declarationOf(property: PropertySpec, keyword: String): String {
        val marks = property.marks.joinToString("") { "@${targetOf(it.site)}:${it.text} " }
        val modifier = if (property.overrides) "override " else ""
        val initial = initialOf(property)?.let { " = $it" }.orEmpty()
        return "$marks$modifier$keyword ${property.name}: ${typeOf(property)}$initial"
    }

    private fun targetOf(site: Site): String = when (site) {
        Site.FIELD -> "field"
        Site.GETTER -> "get"
        Site.PARAM -> "param"
    }

    private fun typeOf(property: PropertySpec): String =
        if (property.initial == Initial.NULL) "${property.type}?" else property.type

    private fun initialOf(property: PropertySpec): String? = when (property.initial) {
        Initial.NONE -> null
        Initial.NULL -> "null"
        Initial.EMPTY -> when (property.container) {
            Container.SCALAR -> "\"\""
            Container.LIST -> "emptyList()"
            Container.MAP -> "emptyMap()"
        }
        Initial.FILLED -> {
            val defaultText = checkNotNull(property.defaultValue) { "missing default sentinel for ${property.name}" }
            val value = if (property.wrapped) "${property.element}(\"$defaultText\")" else "\"$defaultText\""
            when (property.container) {
                Container.SCALAR -> value
                Container.LIST -> "listOf($value)"
                Container.MAP -> "mapOf(\"k0\" to $value)"
            }
        }
        Initial.BUILT -> "${Names.PART}()"
    }
}

/** The mark the interface getter that [property] overrides carries. */
internal fun markOf(property: PropertySpec): String =
    MarkTexts.of(Protection.entries.first { it.property == property.name })
