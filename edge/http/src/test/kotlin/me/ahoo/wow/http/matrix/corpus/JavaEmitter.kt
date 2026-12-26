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

/** Writes the Java of a case whose form is Java's: its classes, and the interface whose getters they override. */
internal object JavaEmitter {
    private val IMPORTS: String = listOf(
        "com.fasterxml.jackson.annotation.JsonCreator",
        "com.fasterxml.jackson.annotation.JsonInclude",
        "com.fasterxml.jackson.annotation.JsonProperty",
        "java.util.Arrays",
        "java.util.List",
        "java.util.Map",
        "me.ahoo.wow.api.query.annotation.Sensitive",
        "me.ahoo.wow.api.query.annotation.SensitivityLevel",
        "tools.jackson.databind.PropertyNamingStrategies",
        "tools.jackson.databind.annotation.JsonNaming",
    ).joinToString("\n") { "import $it;" }

    /** The Java sources of [case], each by the name of its one type; none for a case of a Kotlin form. */
    fun sourcesOf(case: CorpusCase): Map<String, String> {
        if (!case.form.isJava) return emptyMap()
        val classes = classesOf(case).filter { it.form.isJava }
        val types = classes.associate { it.name to classOf(it) } + vaultOf(case, classes)
        return types.mapValues { (_, type) -> "package ${case.packageName};\n\n$IMPORTS\n\n$type\n" }
    }

    private fun vaultOf(case: CorpusCase, classes: List<ClassSpec>): Map<String, String> {
        val overridden = classes.flatMap { it.properties }.filter { it.overrides }
        if (overridden.isEmpty()) return emptyMap()
        val getters = overridden.joinToString("\n") { property ->
            "    @${markOf(property)} ${property.type} ${accessorOf(property, case.form)}();"
        }
        return mapOf(Names.VAULT to "public interface ${Names.VAULT} {\n$getters\n}")
    }

    private fun classOf(spec: ClassSpec): String {
        val naming = if (spec.snakeCase) "@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)\n" else ""
        return naming + if (spec.form == Form.JAVA_RECORD) recordOf(spec) else beanOf(spec)
    }

    private fun interfacesOf(spec: ClassSpec): String =
        if (spec.interfaces.isEmpty()) "" else spec.interfaces.joinToString(prefix = " implements ")

    /**
     * A record. Its accessor is written out where the property is marked on it, or where an interface's is: javac
     * copies the component's annotations to an accessor it writes itself, and there they win over the interface's.
     */
    private fun recordOf(spec: ClassSpec): String {
        val components = spec.properties.joinToString(",\n") { property ->
            "    ${annotationsOf(property, Site.FIELD)}${property.type} ${property.name}"
        }
        val accessors = spec.properties.filter { it.overrides || it.marksAt(Site.GETTER).isNotEmpty() }
            .joinToString("\n") { "    @Override\n${getterOf(it, spec.form)}" }
        return "public record ${spec.name}(\n$components\n)${interfacesOf(spec)} {\n$accessors\n}"
    }

    /** A final class of private fields: read by its setters, or by a creator where an empty value stands for none. */
    private fun beanOf(spec: ClassSpec): String {
        val isImmutable = spec.properties.any { it.initial == Initial.EMPTY }
        val fields = spec.properties.joinToString("\n") { property ->
            val modifier = if (isImmutable) "private final" else "private"
            val initial = if (isImmutable) "" else initialOf(property)?.let { " = $it" }.orEmpty()
            "    ${annotationsOf(property, Site.FIELD)}$modifier ${property.type} ${property.name}$initial;"
        }
        val getters = spec.properties.joinToString("\n") { property ->
            (if (property.overrides) "    @Override\n" else "") + getterOf(property, spec.form)
        }
        val writers = if (isImmutable) creatorOf(spec) else spec.properties.joinToString("\n", transform = ::setterOf)
        val body = listOf(fields, writers, getters, equalityOf(spec)).joinToString("\n\n")
        return "public final class ${spec.name}${interfacesOf(spec)} {\n$body\n}"
    }

    /** The creator, which reads a value left out as the empty one it stands for; it is bound by parameter names. */
    private fun creatorOf(spec: ClassSpec): String {
        val parameters = spec.properties.joinToString { "${it.type} ${it.name}" }
        val assignments = spec.properties.joinToString("\n") { property ->
            val given = property.name
            val value = initialOf(property)?.let { "$given == null ? $it : $given" } ?: given
            "        this.$given = $value;"
        }
        return "    @JsonCreator\n    public ${spec.name}($parameters) {\n$assignments\n    }"
    }

    private fun setterOf(property: PropertySpec): String {
        val name = property.name
        val rename = property.marksAt(Site.FIELD)
            .firstOrNull { it.startsWith("JsonProperty(value = ") }
            ?.let { "@$it " }
            .orEmpty()
        return "    ${rename}public void set${name.capitalized()}(${property.type} $name) { this.$name = $name; }"
    }

    private fun getterOf(property: PropertySpec, form: Form): String {
        val marks = annotationsOf(property, Site.GETTER)
        return "    ${marks}public ${property.type} ${accessorOf(property, form)}() { return ${property.name}; }"
    }

    private fun accessorOf(property: PropertySpec, form: Form): String =
        if (form == Form.JAVA_RECORD) property.name else "get${property.name.capitalized()}"

    private fun equalityOf(spec: ClassSpec): String {
        val name = spec.name
        val values = spec.properties.joinToString { it.name }
        return listOf(
            "    private List<Object> values() { return Arrays.<Object>asList($values); }",
            "    @Override",
            "    public boolean equals(Object other) {",
            "        return other instanceof $name && (($name) other).values().equals(values());",
            "    }",
            "    @Override",
            "    public int hashCode() { return values().hashCode(); }",
        ).joinToString("\n")
    }

    private fun annotationsOf(property: PropertySpec, site: Site): String =
        property.marksAt(site).joinToString("") { "@$it " }

    private fun initialOf(property: PropertySpec): String? = when (property.initial) {
        Initial.NONE, Initial.NULL, Initial.BUILT -> null
        Initial.EMPTY -> when (property.container) {
            Container.SCALAR -> "\"\""
            Container.LIST -> "List.of()"
            Container.MAP -> "Map.of()"
        }
        Initial.FILLED -> {
            val defaultText = checkNotNull(property.defaultValue) { "missing default sentinel for ${property.name}" }
            val value = if (property.wrapped) "new ${property.element}(\"$defaultText\")" else "\"$defaultText\""
            when (property.container) {
                Container.SCALAR -> value
                Container.LIST -> "List.of($value)"
                Container.MAP -> "Map.of(\"k0\", $value)"
            }
        }
    }

    private fun String.capitalized(): String = replaceFirstChar { it.uppercase() }
}
