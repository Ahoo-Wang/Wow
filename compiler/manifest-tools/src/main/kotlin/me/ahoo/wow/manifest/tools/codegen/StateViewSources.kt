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

package me.ahoo.wow.manifest.tools.codegen

import me.ahoo.wow.manifest.Additional
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.JsonType
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.Schema
import me.ahoo.wow.manifest.Schemas
import me.ahoo.wow.manifest.tools.schema.KotlinNames
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.WireTypes

/**
 * The views of a context's aggregate states generated from its contract, beside its
 * `<Context>Contract` ([ContractSources]): per state an aggregate publishes, `<package>.<State>View`, an immutable
 * `data class` of the state's fields, which another context reads the state as (a class of no field is a plain class
 * equal to every other of its type, below).
 *
 * - The package is the one the aggregate's command and event classes share (the api module's aggregate package), the
 *   name the state class's simple name followed by `View`: `OrderState` is `OrderStateView`, never the domain's own
 *   name, which a server module sees beside it. The view carries `@StateView` naming its aggregate,
 *   `context.aggregate`, so a typed read of it finds the aggregate's snapshots; a state two aggregates share fails the
 *   generation, since a view is of one aggregate.
 * - Fields only: a field is nullable when its type accepts `null`, and one the state schema does not require is
 *   nullable and `null` by default too (unless its schema declares a renderable `default`, #9049); non-null `List`, `Set`, and
 *   `Map` fields without an explicit schema `default` default to `emptyList()`, `emptySet()`, and `emptyMap()` (#9487)
 *   so additive collection fields stay source-compatible for downstream named-argument callers. Reading ignores a field
 *   the view does not know (Wow's JSON does), so a field the producer adds breaks no reader.
 *   A field whose JSON name holds a dash names its getter, `@get:JsonProperty("first-name")`: Jackson would
 *   name the getter of `` `first-name` `` by its name cut at the dash, `first`, which no state holds (#9077).
 * - A write-only property is no field of the view nor of a class it copies (#8858): no read answers it and no
 *   published stream carries it, so a view that required it could read no state. A property is write-only as a read
 *   removes it ([StateFields.writeOnlyNames]): marked `writeOnly` on itself, on its `$ref`'s definition, on an `allOf`
 *   member or on every alternative, in any `allOf` part of its object. A class whose every property is write-only has
 *   no field, so it is generated as a plain class, since a data class needs at least one; it is equal to every other
 *   instance of its type, as a data class of no field would be. A state of write-only properties alone keeps its
 *   view, the one [PeerContracts.viewsOf] lists.
 * - A field's type is read from its schema ([WireTypes]): a `format` names the type a plain JSON type does not
 *   (`int64` a `Long`, `date-time` an `Instant`), `uniqueItems` a `Set`, and `x-wow-class` a class: one on the api's
 *   class path ([onClassPath]) is referenced, a domain's own object or enumeration is copied into the view as a nested
 *   class of its fields or constants. A polymorphic class (`@JsonSubTypes`: its subtypes' alternatives under its
 *   `x-wow-class`) is referenced, the class on the api's class path, which reads each subtype by its discriminator. A
 *   free shape is read as Wow reads one elsewhere: any value is a Jackson `JsonNode`, an object of no class and no
 *   properties an `ObjectNode`, unless `additionalProperties` gives its values a schema, a typed `Map<String, V>`;
 *   every api module has Jackson through `wow-api`. A type the schema does not determine (an integer of no format, an
 *   object of properties but no class, a polymorphic class not on the api's class path, a parameterized class of the
 *   domain, an enumeration constant that is not a Kotlin name) fails the generation, naming the field.
 * - A computed property of the state (a getter Jackson writes, `readOnly` in the schema) is a field of the view too:
 *   the published state holds it.
 * - A state the contract withholds (`publishState = false`) has no view, nor has a state of no field.
 */
internal class StateViewSources(
    private val defs: Map<String, Any?>,
    /** The package of each context's contract, by context name: a view's package when its aggregate's classes share none. */
    private val contractPackages: Map<String, String>,
    private val onClassPath: (String) -> Boolean,
) {
    private val schemas = Schemas(defs)

    fun of(context: ContextManifest): List<ContractSources.Source> {
        // The names of [PeerContracts.viewsOf], which the contract jar lists ([namesOf]): a view is of one aggregate,
        // a typed read of it or a handler of its events names one.
        val views = viewsOf(context)
        return context.aggregates.mapNotNull { aggregate ->
            val view = views[aggregate.name] ?: return@mapNotNull null
            source(
                view.substringBeforeLast('.', ""),
                view.substringAfterLast('.'),
                Manifest.schemaKey(aggregate.state.schema),
                "${context.name}.${aggregate.name}",
            )
        }
    }

    /** The binary names of the views [of] generates for [context], as [PeerContracts.STATE_VIEWS_RESOURCE] lists them. */
    fun namesOf(context: ContextManifest): Collection<String> = viewsOf(context).values

    /**
     * The Kotlin type of a value of [schema], at [field] of [aggregate]'s state, as [context]'s view of the state types
     * it: the one mapping of the views and of their contract's query fields. Null when the value is of a class the view
     * would copy and the state has no view to hold the copy, or when the view could not type it.
     */
    fun typeOf(context: ContextManifest, aggregate: AggregateManifest, schema: Any?, field: String): Type? {
        val state = Manifest.schemaKey(aggregate.state.schema)
        if (schemas[state] == null) return null
        val view = viewsOf(context)[aggregate.name]
        return try {
            View(view?.let(KotlinNames::qualified) ?: "", classOf(state), copies = view != null).typeOf(schema, field)
        } catch (_: IllegalStateException) {
            null
        }
    }

    private fun viewsOf(context: ContextManifest): Map<String, String> =
        PeerContracts.viewsOf(context, schemas, PeerContracts.contractPackageOf(context, contractPackages))

    private fun source(pkg: String, name: String, state: String, aggregate: String): ContractSources.Source {
        val root = schemaOf(state)
        val body = View(name, classOf(state)).dataClass(name, state, root.tree, "", setOf(state))
        val text = buildString {
            appendLine("// Generated by the Wow Gradle plugin from this api module's contract; do not edit.")
            appendLine("package ${KotlinNames.qualified(pkg)}")
            appendLine()
            appendLine("/**")
            appendLine(" * The state of `$aggregate` as another context reads it, from its contract.")
            words(root).forEach { appendLine(" * ${comment(it)}") }
            appendLine(" */")
            appendLine("@me.ahoo.wow.api.read.StateView(${literal(aggregate)})")
            append(body)
        }
        val from = "the view of the state $state of $aggregate"
        return ContractSources.Source("${pkg.replace('.', '/')}/$name.kt", text, from)
    }

    /**
     * The view [root] of the state class [state] being generated, with the domain's own types it copies; one that
     * [copies] nothing names only the types of the class path, for a state without a view.
     */
    private inner class View(private val root: String, private val state: String, private val copies: Boolean = true) {
        /** The nested class names of the copied classes, by binary name. */
        private val nested = linkedMapOf<String, String>()
        private val bodies = mutableListOf<String>()

        /**
         * The data class [name] of the object [schema], the class [binary], at [indent], with its nested copies: a
         * plain class when [schema] has no property a read answers.
         */
        fun dataClass(
            name: String,
            binary: String,
            schema: Map<String, Any?>,
            indent: String,
            seen: Set<String> = emptySet(),
        ): String {
            val writeOnly = StateFields.writeOnlyNames(schema, defs, seen)
            val properties = properties(schema, seen).filterKeys { it !in writeOnly }
            val required = required(schema, seen)
            val fields = properties.map { (field, property) ->
                val type = typeOf(property, "$binary.$field")
                val defaultExpr = StateViewDefaults.render(property, type, schemas, KEYWORDS, ::literal)
                val nullable = type.nullable || (field !in required && defaultExpr == null)
                val default = defaultExpr ?: StateViewDefaults.fallback(property, type, nullable)
                buildString {
                    append(kdoc(words(property, schemas), "$indent    "))
                    // Jackson names a dash-named property's getter by its name cut at the dash (#9077).
                    if ('-' in field) append("$indent    @get:$JSON_PROPERTY(${literal(field)})\n")
                    append("$indent    val ${identifier(field, "$binary.$field")}: ${type.name}")
                    if (nullable) append("?")
                    if (default != null) append(" = $default")
                    append(",")
                }
            }
            return buildString {
                // The view and each class it copies: an annotation marks the class file it is on alone.
                append("$indent${ContractSources.GENERATED}\n")
                val members = mutableListOf<String>()
                if (fields.isEmpty()) {
                    // No property a read answers: a data class needs one, so a plain class, equal as one would be.
                    append("${indent}public class $name()")
                    members += plainMembers(name, "$indent    ")
                } else {
                    append("${indent}public data class $name(\n")
                    fields.forEach { appendLine(it) }
                    append("$indent)")
                }
                // The root holds every copy, so each is named once, `<View>.<Type>`.
                var index = 0
                if (indent.isEmpty()) {
                    while (index < bodies.size) members += bodies[index++]
                }
                if (members.isEmpty()) {
                    appendLine()
                } else {
                    appendLine(" {")
                    members.forEachIndexed { at, member ->
                        if (at > 0) appendLine()
                        append(member)
                    }
                    appendLine("$indent}")
                }
            }
        }

        /** What a data class of no field would have of [name], at [indent]: every instance equal, printed `name()`. */
        private fun plainMembers(name: String, indent: String): String = buildString {
            appendLine("${indent}override fun equals(other: kotlin.Any?): kotlin.Boolean = other is $name")
            appendLine()
            appendLine("${indent}override fun hashCode(): kotlin.Int = 0")
            appendLine()
            appendLine("${indent}override fun toString(): kotlin.String = ${literal("$name()")}")
        }

        /** The Kotlin type of a value of [schema], at [field] (`class.field`, for a failure's message). */
        fun typeOf(schema: Any?, field: String): Type {
            val node = schema as? Map<*, *> ?: fail(field, "its schema is no object")
            return typeOf(schemas.of(node), field)
        }

        private fun typeOf(schema: Schema, field: String): Type {
            // Any value: Jackson reads a JSON null into the node too.
            if (schema.tree.isEmpty()) return Type(JSON_NODE, nullable = false)
            if (schema.wow.className == null) {
                schema.ref?.let { ref ->
                    val definition = schema.target ?: fail(field, "its schema refers to $ref, which is not defined")
                    return typeOf(definition, field)
                }
            }
            alternatives(schema)?.let { alternatives ->
                // A polymorphic class: its subtypes' alternatives, under the base class that holds them all.
                schema.wow.className?.let { return polymorphicType(it, alternatives, field) }
                val values = alternatives.filterNot { it.isNullAlternative }
                if (values.size != 1) fail(field, "it is one of several types (anyOf/oneOf)")
                // A union a property gives its one subtype to holds no null unless one is among its alternatives.
                val type = typeOf(values.single(), field)
                return type.copy(nullable = type.nullable || alternatives.any { it.isNullAlternative })
            }
            val nullable = JsonType.NULL in schema.types
            val binary = schema.wow.className
            val name = binary?.let { classType(it, schema, field) }
                ?: jsonType((schema.types - JsonType.NULL).singleOrNull(), schema, field)
            return Type(name, nullable)
        }

        /**
         * The type of a value of the polymorphic class [binary], one of [alternatives], its subtypes: the class on the
         * api's class path, which Jackson reads each subtype as by its discriminator. A view cannot copy a class
         * hierarchy, so one that is not on the class path fails.
         */
        private fun polymorphicType(binary: String, alternatives: List<Schema>, field: String): Type {
            if ('(' in binary) fail(field, "it is of the parameterized class $binary")
            if (!onClassPath(binary)) {
                fail(field, "it is of the polymorphic class $binary, which is not on the api's class path")
            }
            return Type(KotlinNames.qualified(binary), nullable = alternatives.any { it.isNullAlternative })
        }

        /** The Kotlin type of a value of the JSON [type] that [schema] describes, its class unnamed. */
        private fun jsonType(type: JsonType?, schema: Schema, field: String): String = when (type) {
            JsonType.STRING -> schema.format?.let(WireTypes.TYPES::get) ?: "kotlin.String"
            JsonType.BOOLEAN -> "kotlin.Boolean"
            JsonType.INTEGER -> integerType(schema, field)
            JsonType.NUMBER -> schema.format?.let(WireTypes.TYPES::get) ?: "kotlin.Double"
            JsonType.ARRAY -> arrayType(schema, field)
            JsonType.OBJECT -> mapType(schema, field)
            else -> fail(field, "its type is ${schema[TYPE] ?: "not given"}")
        }

        private fun arrayType(schema: Schema, field: String): String {
            if (schema.itemsClosed) fail("$field[]", "its schema is no object")
            val item = schema.items?.let { typeOf(it, "$field[]") } ?: Type(JSON_NODE, nullable = false)
            val collection = if (schema.uniqueItems) "kotlin.collections.Set" else "kotlin.collections.List"
            return "$collection<${item.text}>"
        }

        private fun integerType(schema: Schema, field: String): String {
            val format = schema.format ?: fail(field, "it is an integer of no format")
            return WireTypes.TYPES[format] ?: fail(field, "it is an integer of the format $format")
        }

        /**
         * An object of no class: a typed map of the values `additionalProperties` describes, or, free (any property, of
         * any value), a Jackson `ObjectNode`, as Wow reads any other free shape.
         */
        private fun mapType(schema: Schema, field: String): String {
            if (properties(schema.tree).isNotEmpty()) fail(field, "it is an object of no class")
            return when (val additional = schema.additional) {
                Additional.Unsaid, Additional.Open -> OBJECT_NODE
                is Additional.Of -> if (additional.schema.tree.isEmpty()) {
                    OBJECT_NODE
                } else {
                    "kotlin.collections.Map<kotlin.String, ${typeOf(additional.schema, "$field{}").text}>"
                }
                Additional.Closed -> fail(field, "it is an object that accepts no property")
            }
        }

        /** The type of the class [binary]: referenced on the class path, else copied from [schema]. */
        private fun classType(binary: String, schema: Schema, field: String): String {
            WireTypes.KOTLIN_TYPES[binary]?.let { return it }
            if ('(' in binary) fail(field, "it is of the parameterized class $binary")
            if (binary == state && copies) return root
            if (onClassPath(binary)) return KotlinNames.qualified(binary)
            if (!copies) fail(field, "it is of the class $binary, which only a view copies")
            nested[binary]?.let { return "$root.$it" }
            val simple = simpleName(binary)
            if (simple == simpleName(root) || simple in nested.values) {
                fail(field, "it is of the class $binary, whose simple name another copied class of the view has")
            }
            val enum = schema.enumValues
            when {
                enum != null -> {
                    nested[binary] = simple
                    bodies += enumClass(simple, binary, enum, field)
                }
                properties(schema.tree).isNotEmpty() -> {
                    nested[binary] = simple
                    // Reserved before its fields are read: a recursive class refers to itself.
                    val index = bodies.size
                    bodies += ""
                    bodies[index] = buildString {
                        appendLine("    /** `${comment(binary)}`, as the view copies it. */")
                        append(dataClass(simple, binary, schema.tree, "    "))
                    }
                }
                else -> fail(
                    field,
                    "it is of the class $binary, which is not on the api's class path and has no fields"
                )
            }
            return "$root.$simple"
        }

        private fun enumClass(name: String, binary: String, values: List<*>, field: String): String = buildString {
            val constants = values.map { value ->
                val constant = value as? String
                if (constant == null || !IDENTIFIER.matches(constant) || constant in KEYWORDS) {
                    fail(field, "the enumeration $binary has the value $value, which is no Kotlin name")
                }
                constant
            }
            appendLine("    /** `${comment(binary)}`, as the view copies it. */")
            appendLine("    ${ContractSources.GENERATED}")
            appendLine("    public enum class $name {")
            constants.forEach { appendLine("        $it,") }
            appendLine("    }")
        }
    }

    /** A Kotlin type [name], [nullable] when its schema accepts `null`. */
    data class Type(val name: String, val nullable: Boolean) {
        val text: String get() = if (nullable) "$name?" else name
    }

    private fun schemaOf(state: String): Schema =
        schemas[state] ?: error("The contract defines no schema of the state $state.")

    /** The JVM binary class name of the state [key]: its `x-wow-class`. */
    private fun classOf(key: String): String = checkNotNull(schemaOf(key).wow.className) {
        "The contract schema $key carries no ${WireTypes.CLASS_KEYWORD}."
    }

    /**
     * The properties of [schema], its `$ref` target in [defs], and its `allOf` parts, where an unwrapped member's or
     * a `$ref`'d part's properties are, named as Jackson writes them (#7524, #9011): the view reads what the snapshot
     * holds, flat.
     */
    @Suppress("UNCHECKED_CAST")
    private fun properties(schema: Map<*, *>, seen: Set<String> = emptySet()): Map<String, Any?> =
        SchemaShapes.parts(schema, defs, seen).fold(linkedMapOf()) { properties, part ->
            properties.apply { putAll(part[PROPERTIES] as? Map<String, Any?> ?: emptyMap()) }
        }

    /** What [schema], its `$ref` target, and its `allOf` parts require: the `required` of all parts together. */
    private fun required(schema: Map<*, *>, seen: Set<String>): Set<String> =
        SchemaShapes.parts(schema, defs, seen)
            .flatMap { (it[REQUIRED] as? List<*>).orEmpty() }
            .map { it.toString() }
            .toSet()

    private companion object {
        const val TYPE = "type"
        const val PROPERTIES = "properties"
        const val REQUIRED = "required"
        const val HEX = 16
        const val UNICODE_DIGITS = 4

        /** The Jackson types of a free value and a free object. */
        const val JSON_NODE = "tools.jackson.databind.JsonNode"
        const val OBJECT_NODE = "tools.jackson.databind.node.ObjectNode"

        /** The annotation that names a dash-named field's getter, which Jackson would name by its name cut at the dash. */
        const val JSON_PROPERTY = "com.fasterxml.jackson.annotation.JsonProperty"

        val IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")

        /** Kotlin's hard keywords, which a name cannot be without backticks. */
        val KEYWORDS = setOf(
            "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in", "interface", "is",
            "null", "object", "package", "return", "super", "this", "throw", "true", "try", "typealias", "typeof",
            "val", "var", "when", "while",
        )

        /** The characters a JVM name cannot hold, even between backticks. */
        val FORBIDDEN = setOf('.', ';', '[', ']', '/', '<', '>', ':', '\\', '`', '\n', '\r')

        fun fail(field: String, reason: String): Nothing =
            error("The state view cannot type the field $field: $reason. Reference a class of the api instead.")

        fun alternatives(schema: Schema): List<Schema>? =
            schema.anyOf.ifEmpty { schema.oneOf }.takeIf { it.isNotEmpty() }

        /** The words of [schema]: its `title` and `description`, falling back through `$ref` and nullable alternatives. */
        fun words(schema: Schema, seen: Set<String> = emptySet()): List<String> = listOfNotNull(
            wordOf(schema, seen) { it.words.title },
            wordOf(schema, seen) { it.words.description },
        )

        fun words(schema: Any?, schemas: Schemas): List<String> =
            (schema as? Map<*, *>)?.let { words(schemas.of(it)) }.orEmpty()

        private fun wordOf(schema: Schema, seen: Set<String>, pick: (Schema) -> String?): String? {
            pick(schema)?.takeIf(String::isNotBlank)?.let { return it }
            val refKey = schema.refKey
            if (refKey != null && refKey !in seen) return schema.target?.let { wordOf(it, seen + refKey, pick) }
            val nonNull = alternatives(schema)?.takeIf { it.any(Schema::isNullAlternative) }
                ?.filterNot(Schema::isNullAlternative)?.singleOrNull()
            return nonNull?.let { wordOf(it, seen, pick) }
        }

        /** The KDoc of a property that says [words] at [indent]: one line for one, the title as the summary of two. */
        fun kdoc(words: List<String>, indent: String): String = when (words.size) {
            0 -> ""
            1 -> "$indent/** ${comment(words.single())} */\n"
            else -> listOf("/**", " * ${comment(words.first())}", " *", " * ${comment(words.last())}", " */")
                .joinToString("") { "$indent$it\n" }
        }

        /** The Kotlin name of the field [name], between backticks when it is not a plain name. */
        fun identifier(name: String, field: String): String = when {
            IDENTIFIER.matches(name) && name !in KEYWORDS -> name
            name.isEmpty() || name.any { it in FORBIDDEN } -> fail(field, "its name is no Kotlin name")
            else -> "`$name`"
        }

        /** The simple name of the binary name [binary]: `a.b.Outer$Inner` is `Inner`. */
        fun simpleName(binary: String): String = binary.substringAfterLast('.').substringAfterLast('$')

        /**
         * [value] as a Kotlin string literal: the backslash, the quote and the dollar escaped, and every control
         * character, since a line break cannot stand inside `"…"` (#9840).
         */
        fun literal(value: String): String = buildString(value.length + 2) {
            append('"')
            value.forEach { ch ->
                when {
                    ch == '\\' -> append("\\\\")
                    ch == '"' -> append("\\\"")
                    ch == '$' -> append("\\$")
                    ch == '\n' -> append("\\n")
                    ch == '\r' -> append("\\r")
                    ch == '\t' -> append("\\t")
                    ch.isISOControl() -> append("\\u").append(ch.code.toString(HEX).padStart(UNICODE_DIGITS, '0'))
                    else -> append(ch)
                }
            }
            append('"')
        }
    }
}

/** [text] on one line of a KDoc comment, which it can neither open nor close. */
internal fun comment(text: String): String =
    text.replace("/*", "&#47;*").replace("*/", "*&#47;").replace(Regex("\\s*\\n\\s*"), " ")
