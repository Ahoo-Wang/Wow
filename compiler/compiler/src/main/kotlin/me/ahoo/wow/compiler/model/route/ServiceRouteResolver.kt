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

package me.ahoo.wow.compiler.model.route

import com.google.devtools.ksp.isPrivate
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier
import me.ahoo.wow.api.annotation.RouteMethod
import me.ahoo.wow.api.annotation.RouteQuery
import me.ahoo.wow.api.annotation.ServiceRoute
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.compiler.model.symbol.AnnotationSet
import me.ahoo.wow.compiler.model.symbol.Descriptions
import me.ahoo.wow.compiler.model.symbol.allSuperTypesExpanded
import me.ahoo.wow.compiler.model.symbol.argumentsOf
import me.ahoo.wow.compiler.model.symbol.binaryName
import me.ahoo.wow.compiler.model.symbol.classOf
import me.ahoo.wow.compiler.model.symbol.expandAliases
import me.ahoo.wow.compiler.model.symbol.isKotlinProtected
import me.ahoo.wow.compiler.model.symbol.isOf
import me.ahoo.wow.compiler.model.symbol.render
import me.ahoo.wow.compiler.model.symbol.renderInFull
import me.ahoo.wow.compiler.model.symbol.sourceName
import me.ahoo.wow.compiler.model.symbol.unreachableReason
import me.ahoo.wow.manifest.Manifest

/** A parameter of a service route's function, as its binding passes it. */
internal sealed interface RouteArgument {
    /** The path variable [name], read as [type] (a Kotlin type, `kotlin.Int`). */
    data class Path(val name: String, val type: String) : RouteArgument

    /** The query parameter [name], read as [type]; [required] when the parameter is not nullable. */
    data class Query(val name: String, val type: String, val required: Boolean) : RouteArgument

    /** The request body, of [type] (rendered with its arguments). */
    data class Body(val type: String) : RouteArgument

    /** The call. */
    data object Call : RouteArgument
}

/**
 * A `@ServiceRoute` function: its class ([handler], a binary name for the Manifest and [handlerType] for the code),
 * the route's [name], [method] and [path] (below the context), the function's [arguments] in their order, the schema
 * [request] and [response] (inline schemas: a class's `$ref`, or an array of one; null for none, `Unit` answering 204),
 * and the [errors] it lists.
 */
internal data class ServiceRouteBinding(
    val handler: String,
    val handlerType: String,
    val function: String,
    val name: String,
    val method: RouteMethod,
    val path: String,
    val arguments: List<RouteArgument>,
    val parameterSchemas: Map<String, Map<String, Any?>>,
    val request: Map<String, Any?>?,
    val response: Map<String, Any?>?,
    val responseOptional: Boolean,
    val errors: List<String>,
    val description: String?,
    val deprecated: Boolean,
    val problems: List<String>,
)

/**
 * Reads `@ServiceRoute` functions: a `suspend` member of a class, whose parameters are path
 * variables (named as in the path), `@RouteQuery` parameters, at most one [RouteCall] and, on a method with a body,
 * one body; scalars only in the path and the query; a body and an answer of a class, or a `List`, a `Set` or a
 * `Collection` of one, or a Jackson `ObjectNode` for a JSON object of any shape; never a map, a scalar, a bare
 * `JsonNode` or a stream (`Flow`, a `Publisher`); `Unit` answers 204, and a nullable answer may.
 */
internal object ServiceRouteResolver {
    val SERVICE_ROUTE: String = ServiceRoute::class.java.name
    private val ROUTE_QUERY: String = RouteQuery::class.java.name
    private val ROUTE_CALL: String = RouteCall::class.java.name
    private val VARIABLE = Regex("\\{([A-Za-z][A-Za-z0-9]*)}")
    private val SEGMENT = Regex("[a-z0-9]+(-[a-z0-9]+)*|\\{[A-Za-z][A-Za-z0-9]*}")
    private val NAME = Regex("[a-z][A-Za-z0-9]*")
    private const val METHOD = "method"
    private const val PATH = "path"
    private const val NAME_ARGUMENT = "name"
    private const val ERRORS = "errors"
    private const val SET = "kotlin.collections.Set"
    private val COLLECTIONS = setOf("kotlin.collections.List", SET, "kotlin.collections.Collection")

    /**
     * Jackson's object tree, a body or an answer that is a JSON object of any shape, such as a relayed command's.
     * Every other `JsonNode` subtype (`JsonNode` itself, `ArrayNode`, scalar nodes such as `StringNode`, …) is refused
     * so no Manifest ever references a Jackson class in `$defs`.
     */
    private const val JSON_NODE = "tools.jackson.databind.JsonNode"
    private val TREES: Map<String, Map<String, Any?>> =
        mapOf("tools.jackson.databind.node.ObjectNode" to mapOf("type" to "object"))

    /**
     * Jackson 2's package: its tree, refused as everywhere else, since Wow's JSON is Jackson 3's, which writes it as a
     * bean of its getters, not as the JSON it holds.
     */
    private const val JACKSON_2 = "com.fasterxml.jackson.databind."

    /** The JSON Schema of each scalar a path variable or a query parameter may be, by Kotlin type. */
    private val SCALARS: Map<String, Map<String, Any?>> = mapOf(
        "kotlin.String" to mapOf("type" to "string"),
        "kotlin.Int" to mapOf("type" to "integer", "format" to "int32"),
        "kotlin.Long" to mapOf("type" to "integer", "format" to "int64"),
        "kotlin.Double" to mapOf("type" to "number"),
        "kotlin.Boolean" to mapOf("type" to "boolean"),
    )

    /** Types an answer or a body may not be: a collection, a map, a stream or a scalar has no schema of its own. */
    private val NOT_A_SCHEMA = setOf(
        "kotlin.collections.Map",
        "kotlin.Array",
        "kotlinx.coroutines.flow.Flow",
        "org.reactivestreams.Publisher",
        "reactor.core.publisher.Flux",
        "reactor.core.publisher.Mono",
        "kotlin.Any",
    ) + SCALARS.keys

    /**
     * The route [function], annotated `@ServiceRoute`; one whose `@ServiceRoute` has an argument without a value is
     * read no further, with that problem.
     */
    fun read(function: KSFunctionDeclaration): ServiceRouteBinding {
        val owner = function.parentDeclaration as? KSClassDeclaration
        val unread = mutableListOf<String>()
        val route = function.argumentsOf(ServiceRoute::class, unread)
            ?: return unreadBinding(function, owner, unread)
        val method = RouteMethod.valueOf(route.enumName(METHOD))
        val path = route.string(PATH)
        val name = route.string(NAME_ARGUMENT).ifBlank { null } ?: function.simpleName.asString()
        val reading = Reading("${owner?.simpleName?.asString() ?: "?"}.${function.simpleName.asString()}", method)
        reading.checkFunction(function, owner, name)
        reading.problems += AnnotationSet.nameProblems(
            function,
            "service route ${reading.where}",
            AnnotationSet.NameSites.SERVICE_ROUTE,
        )
        reading.checkPath(path)
        val arguments = function.parameters.map(reading::argument)
        reading.checkBound(arguments)
        val returnType = function.returnType?.resolve()?.expandAliases()
        // A null answer is `204 No Content`: no body, so the answer's schema is its value's alone, and a nullable
        // answer's route may answer no body instead.
        val answer = returnType?.takeUnless { it.declaration.qualifiedName?.asString() == "kotlin.Unit" }
        val response = answer?.let { reading.schemaType(it.makeNotNullable(), "answer") }
        return ServiceRouteBinding(
            handler = owner?.binaryName() ?: "",
            handlerType = owner?.sourceName() ?: "",
            function = function.simpleName.asString(),
            name = name,
            method = method,
            path = path,
            arguments = arguments,
            parameterSchemas = reading.schemas,
            request = reading.request,
            response = response,
            responseOptional = answer?.isMarkedNullable == true,
            errors = route.strings(ERRORS),
            description = Descriptions.of(function, reading.problems),
            deprecated = function.annotations.any { it.isOf("kotlin.Deprecated") },
            problems = reading.problems,
        )
    }

    /** The binding of the route [function] of [owner] whose `@ServiceRoute` is unread: only its [problems]. */
    private fun unreadBinding(
        function: KSFunctionDeclaration,
        owner: KSClassDeclaration?,
        problems: List<String>,
    ): ServiceRouteBinding = ServiceRouteBinding(
        handler = owner?.binaryName() ?: "",
        handlerType = owner?.sourceName() ?: "",
        function = function.simpleName.asString(),
        name = function.simpleName.asString(),
        method = RouteMethod.GET,
        path = "",
        arguments = emptyList(),
        parameterSchemas = emptyMap(),
        request = null,
        response = null,
        responseOptional = false,
        errors = emptyList(),
        description = null,
        deprecated = false,
        problems = problems,
    )

    /** The reading of one route function [where], of [method]: the problems found, the schemas and the body read. */
    private class Reading(val where: String, val method: RouteMethod) {
        val problems = mutableListOf<String>()
        val schemas = linkedMapOf<String, Map<String, Any?>>()
        var request: Map<String, Any?>? = null
        private var variables: List<String> = emptyList()

        /** The parameters that take each query parameter, by its wire name: one each, else refused ([checkBound]). */
        private val queries = linkedMapOf<String, MutableList<String>>()

        fun checkFunction(function: KSFunctionDeclaration, owner: KSClassDeclaration?, name: String) {
            if (owner == null || owner.classKind != ClassKind.CLASS) {
                problems += "service route $where is not a member of a class: the host provides its handler as a bean"
            } else {
                owner.unreachableReason()?.let { reason ->
                    problems += "service route $where's class ${owner.simpleName.asString()} $reason: " +
                        "the generated provider references it, so it is public or internal"
                }
            }
            if (function.isPrivate()) {
                problems += "service route $where is private: the generated provider calls it, so it is public or internal"
            }
            if (function.isKotlinProtected()) {
                problems += "service route $where is protected: the generated provider calls it from outside the " +
                    "class, so it is public or internal"
            }
            if (Modifier.SUSPEND !in function.modifiers) problems += "service route $where is not a suspend function"
            if (!NAME.matches(name)) problems += "service route $where is named $name: a route's name is lowerCamelCase"
        }

        fun checkPath(path: String) {
            if (path.isEmpty() || path.startsWith('/') || path.split('/').any { !SEGMENT.matches(it) }) {
                problems += "service route $where has path '$path': a path below the context, its segments " +
                    "lower-kebab words or {variables}, with no leading slash"
            }
            variables = VARIABLE.findAll(path).map { it.groupValues[1] }.toList()
            variables.groupBy { it }.filterValues { it.size > 1 }.keys.forEach {
                problems += "service route $where names the path variable {$it} twice"
            }
        }

        fun argument(parameter: KSValueParameter): RouteArgument {
            val parameterName = parameter.name?.asString() ?: ""
            val type = parameter.type.resolve().expandAliases()
            val query = parameter.annotations.firstOrNull { it.isOf(ROUTE_QUERY) }
            val argument = when {
                type.declaration.qualifiedName?.asString() == ROUTE_CALL -> RouteArgument.Call
                query != null -> {
                    val name = parameter.argumentsOf(RouteQuery::class, problems)?.string(NAME_ARGUMENT)
                        ?.ifBlank { null } ?: parameterName
                    scalar(type, "query parameter $name")?.let { schemas["query:$name"] = it }
                    queries.getOrPut(name) { mutableListOf() } += parameterName
                    RouteArgument.Query(name, type.makeNotNullable().render(), required = !type.isMarkedNullable)
                }
                parameterName in variables -> {
                    if (type.isMarkedNullable) problems += "service route $where: path variable {$parameterName} is nullable"
                    scalar(type, "path variable {$parameterName}")?.let { schemas["path:$parameterName"] = it }
                    RouteArgument.Path(parameterName, type.makeNotNullable().render())
                }
                else -> body(parameterName, type)
            }
            if (parameter.hasDefault) problems += defaultRefusal(argument, parameterName)
            return argument
        }

        /**
         * Why the parameter [parameterName], bound as [argument], may not have a default value, and what to write
         * instead: the generated binding passes every parameter, so it never takes one, whichever kind it is.
         */
        private fun defaultRefusal(argument: RouteArgument, parameterName: String): String {
            val takeIt = "declare it nullable and take the default in the function ($parameterName ?: …)"
            val given = "is always given: remove the default"
            val (what, instead) = when (argument) {
                is RouteArgument.Query -> "query parameter ${argument.name}" to "a missing one is null: $takeIt"
                is RouteArgument.Body -> "body $parameterName" to "a body of JSON null is null: $takeIt"
                is RouteArgument.Path -> "path variable {${argument.name}}" to "a path variable $given"
                RouteArgument.Call -> "the RouteCall $parameterName" to "the call $given"
            }
            return "service route $where: $what has a default value, which the generated binding cannot take, since " +
                "it passes every parameter; $instead"
        }

        private fun body(parameterName: String, type: KSType): RouteArgument {
            if (!method.hasBody) {
                problems += "service route $where: parameter $parameterName binds nothing, and a ${method.name} " +
                    "takes no body"
            } else if (request != null) {
                problems += "service route $where takes two bodies; another parameter is a path variable, a " +
                    "@RouteQuery or the RouteCall"
            }
            request = schemaType(type, "body")
            // The body's own `?` too: the edge reads a JSON null as the value of a nullable type alone.
            return RouteArgument.Body(type.renderInFull())
        }

        fun checkBound(arguments: List<RouteArgument>) {
            (variables - arguments.filterIsInstance<RouteArgument.Path>().map { it.name }.toSet()).forEach {
                problems += "service route $where: path variable {$it} binds no parameter"
            }
            if (arguments.count { it == RouteArgument.Call } > 1) problems += "service route $where takes two RouteCalls"
            // One query parameter on the wire, which the Manifest, the OpenAPI document and a client would list twice.
            queries.filterValues { it.size > 1 }.forEach { (name, parameters) ->
                val times = if (parameters.size == 2) "twice" else "${parameters.size} times"
                val named = parameters.dropLast(1).joinToString() + " and " + parameters.last()
                problems += "service route $where takes the query parameter $name $times, as its parameters $named; " +
                    "give each its own name with @RouteQuery(name)"
            }
        }

        /** The schema of a scalar parameter: a string, a number, a boolean or an enum's entries; null, told, else. */
        fun scalar(type: KSType, what: String): Map<String, Any?>? {
            val declaration = type.declaration.classOf()
            SCALARS[declaration?.qualifiedName?.asString()]?.let { return it }
            if (declaration?.classKind == ClassKind.ENUM_CLASS) {
                val entries = declaration.declarations.filterIsInstance<KSClassDeclaration>()
                    .filter { it.classKind == ClassKind.ENUM_ENTRY }.map { it.simpleName.asString() }.toList()
                return mapOf("type" to "string", "enum" to entries)
            }
            problems += "service route $where: $what is a ${type.render()}; it is a String, an Int, a Long, a " +
                "Double, a Boolean or an enum"
            return null
        }

        /**
         * The inline schema of a body or an answer: a reference to its class's schema, which its binary name keys, or
         * an array of one for a `List`, a `Set` (of distinct items) or a `Collection`; null, told, for anything else.
         * A nullable type, the value or an item, accepts `null` too ([Manifest.nullableSchema]).
         */
        fun schemaType(type: KSType, what: String): Map<String, Any?>? {
            val schema = valueSchema(type, what) ?: return null
            return if (type.isMarkedNullable) Manifest.nullableSchema(schema) else schema
        }

        private fun valueSchema(type: KSType, what: String): Map<String, Any?>? {
            val name = type.declaration.qualifiedName?.asString()
            TREES[name]?.let { return it }
            val items = type.arguments.singleOrNull()?.type?.resolve()?.expandAliases()
            if (jackson2(type) || items != null && jackson2(items)) {
                problems += "service route $where: its $what is a ${type.render()}, a Jackson 2 tree: Wow's JSON is " +
                    "Jackson 3's, which writes it as a bean of its getters, not as the JSON it holds; take a " +
                    "tools.jackson.databind one"
                return null
            }
            if (name in COLLECTIONS && items != null) {
                val item = itemSchema(items) ?: return refuse(type, what)
                return Manifest.arraySchema(
                    if (items.isMarkedNullable) Manifest.nullableSchema(item) else item,
                    unique = name == SET,
                )
            }
            if (type.arguments.isNotEmpty()) return refuse(type, what)
            return schemaClassOf(type)?.let(Manifest::refSchema) ?: refuse(type, what)
        }

        private fun itemSchema(type: KSType): Map<String, Any?>? =
            TREES[type.declaration.qualifiedName?.asString()] ?: schemaClassOf(type)?.let(Manifest::refSchema)

        private fun jackson2(type: KSType): Boolean =
            type.declaration.qualifiedName?.asString()?.startsWith(JACKSON_2) == true

        /** The binary name of [type]'s class when it has a schema of its own. */
        private fun schemaClassOf(type: KSType): String? {
            val declaration = type.declaration.classOf() ?: return null
            val own = declaration.qualifiedName?.asString() !in NOT_A_SCHEMA &&
                !isJsonNode(declaration) &&
                declaration.classKind != ClassKind.INTERFACE
            return declaration.binaryName().takeIf { own && type.arguments.isEmpty() }
        }

        /** Whether [declaration] is Jackson 3's `JsonNode` or any of its subclasses (`ArrayNode`, `StringNode`, …). */
        private fun isJsonNode(declaration: KSClassDeclaration): Boolean =
            declaration.qualifiedName?.asString() == JSON_NODE ||
                declaration.allSuperTypesExpanded().any { it.declaration.qualifiedName?.asString() == JSON_NODE }

        private fun refuse(type: KSType, what: String): Map<String, Any?>? {
            problems += "service route $where: its $what is a ${type.render()}; it is a class of its own, a Jackson " +
                "ObjectNode, or a List, a Set or a Collection of one, not a map, a scalar, another JsonNode or a stream"
            return null
        }
    }
}
