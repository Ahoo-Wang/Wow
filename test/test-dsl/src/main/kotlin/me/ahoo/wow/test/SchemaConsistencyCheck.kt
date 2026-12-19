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

package me.ahoo.wow.test

import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.introspect.AnnotatedMember
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Optional

/**
 * Checks each committed state and domain event of an [AggregateSpec] against the module's completed Manifest schemas
 * ([ClassPathSchemas]):
 * 1. The JSON written by Wow's state/event mapper validates against the aggregate's state or event schema in `$defs`,
 *    catching runtime shapes static introspection cannot bound (such as an open-class property holding a subclass that
 *    renames, hides, or adds properties, #7965).
 * 2. After redacting every `writeOnly` and `x-wow-sensitive` path declared by the schema, no non-blank value from any
 *    `@Sensitive` member (including hidden/`@JsonIgnore` fields or values inside `Any?`, open classes, or trees)
 *    appears anywhere in the remaining JSON.
 */
internal class SchemaConsistencyCheck(
    private val model: AggregateModel<*>,
    private val codec: EventCodec,
    private val schemas: ClassPathSchemas.AggregateSchemas?,
) {
    private class Pending(val where: String, val outcome: CommandOutcome.Committed)

    private val pending = mutableListOf<Pending>()

    /** Records a committed [outcome] of [command] to check once the command finishes. */
    fun record(command: Command<*>, outcome: CommandOutcome) {
        if (schemas == null || outcome !is CommandOutcome.Committed) return
        val name = "${command.body.javaClass.simpleName} (${command.id})"
        pending += Pending(name, outcome)
    }

    /** Verifies every recorded commit and fails via [located] on the first schema or redaction violation. */
    fun verify(located: (AssertionError, String) -> AssertionError) {
        val aggregateSchemas = schemas ?: return
        val checked = pending.toList()
        pending.clear()
        val validator = SchemaValidator(aggregateSchemas.defs)
        for (entry in checked) {
            val stateProblems = checkState(entry.outcome.state, aggregateSchemas, validator)
            if (stateProblems.isNotEmpty()) {
                throw located(
                    AssertionError(
                        "Committed state ${entry.outcome.state.javaClass.simpleName} disagrees with its Manifest " +
                            "schema:${StructuralDiff.lines(stateProblems)}",
                    ),
                    entry.where,
                )
            }
            for (record in entry.outcome.stream.events) {
                if (record.name in Schedules.EVENTS) continue
                val eventRef = aggregateSchemas.eventSchemas[record.name] ?: continue
                val eventSchema = aggregateSchemas.definition(eventRef) ?: continue
                val eventJson = StateJson.mapper.readTree(record.body)
                val eventInstance = runCatching { codec.decode(model, record) }.getOrNull()
                val eventProblems = checkPayload(eventInstance, eventJson, eventSchema, validator)
                if (eventProblems.isNotEmpty()) {
                    throw located(
                        AssertionError(
                            "Committed event ${record.name} disagrees with its Manifest schema:" +
                                StructuralDiff.lines(eventProblems),
                        ),
                        entry.where,
                    )
                }
            }
        }
    }

    /**
     * Checks a live expected [event] (from `expectEvents`) against its Manifest schema, catching `@Sensitive` values
     * held in hidden/`@JsonIgnore` fields that do not survive JSON decoding.
     */
    fun verifyEvent(event: Any) {
        val aggregateSchemas = schemas ?: return
        val eventType = model.eventType(event.javaClass)
        val eventRef = aggregateSchemas.eventSchemas[eventType.name] ?: return
        val eventSchema = aggregateSchemas.definition(eventRef) ?: return
        val validator = SchemaValidator(aggregateSchemas.defs)
        val problems = checkPayload(event, codec.stateTree(event), eventSchema, validator)
        if (problems.isNotEmpty()) {
            throw AssertionError(
                "Event ${eventType.name} disagrees with its Manifest schema:${StructuralDiff.lines(problems)}",
            )
        }
    }

    private fun checkState(
        state: Any,
        aggregateSchemas: ClassPathSchemas.AggregateSchemas,
        validator: SchemaValidator,
    ): List<String> {
        val stateRef = aggregateSchemas.stateSchema ?: return emptyList()
        val stateSchema = aggregateSchemas.definition(stateRef) ?: return emptyList()
        return checkPayload(state, codec.stateTree(state), stateSchema, validator)
    }

    private fun checkPayload(
        instance: Any?,
        json: JsonNode,
        schema: JsonNode,
        validator: SchemaValidator,
    ): List<String> {
        val problems = mutableListOf<String>()
        problems += validator.validate(json, schema)
        val sensitives = if (instance != null) collectSensitives(instance) else emptyList()
        if (sensitives.isNotEmpty()) {
            val redacted = validator.redact(json, schema)
            findLeaks(redacted, "$", sensitives, problems)
        }
        return problems
    }

    private data class SensitiveLeaf(val sourcePath: String, val value: String) {
        /**
         * Whether [text] holds this value: as the whole of it, or inside it when the value is long enough to tell it
         * apart (#9865): a short value, a gender's `F` or a four-digit PIN, is found inside unrelated text that holds
         * no copy of it.
         */
        fun foundIn(text: String): Boolean = text == value || value.length >= MIN_CONTAINED && value in text

        companion object {
            /** The shortest sensitive value searched for inside longer text, not only as a whole. */
            const val MIN_CONTAINED = 8
        }
    }

    private fun collectSensitives(root: Any): List<SensitiveLeaf> {
        val leaves = mutableListOf<SensitiveLeaf>()
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        walkValue(root, root.javaClass.simpleName, insideSensitive = false, seen, leaves)
        return leaves
    }

    private fun walkValue(
        value: Any?,
        path: String,
        insideSensitive: Boolean,
        seen: MutableSet<Any>,
        leaves: MutableList<SensitiveLeaf>,
    ) {
        if (value == null) return
        val type = value.javaClass
        val sensitive = insideSensitive || isSensitiveType(type)
        when {
            value is CharSequence -> recordCharSequence(value, path, sensitive, leaves)
            isLeafScalar(value, type) -> Unit
            value is Optional<*> -> value.ifPresent { walkValue(it, path, sensitive, seen, leaves) }
            value is Array<*> -> walkIndexed(value, value.asList(), path, sensitive, seen, leaves)
            value is Iterable<*> -> walkIndexed(value, value, path, sensitive, seen, leaves)
            value is Map<*, *> -> walkMap(value, path, sensitive, seen, leaves)
            !isPlatformPackage(type) && seen.add(value) -> walkObject(value, type, path, sensitive, seen, leaves)
        }
    }

    private fun recordCharSequence(
        value: CharSequence,
        path: String,
        sensitive: Boolean,
        leaves: MutableList<SensitiveLeaf>,
    ) {
        val text = value.toString()
        if (sensitive && text.isNotBlank()) leaves += SensitiveLeaf(path, text)
    }

    private fun isLeafScalar(value: Any, type: Class<*>): Boolean =
        type.isEnum || value is Number || value is Boolean

    private fun walkIndexed(
        owner: Any,
        items: Iterable<*>,
        path: String,
        sensitive: Boolean,
        seen: MutableSet<Any>,
        leaves: MutableList<SensitiveLeaf>,
    ) {
        if (!seen.add(owner)) return
        items.forEachIndexed { idx, item -> walkValue(item, "$path[$idx]", sensitive, seen, leaves) }
    }

    private fun walkMap(
        map: Map<*, *>,
        path: String,
        sensitive: Boolean,
        seen: MutableSet<Any>,
        leaves: MutableList<SensitiveLeaf>,
    ) {
        if (!seen.add(map)) return
        map.entries.forEachIndexed { idx, (k, v) ->
            walkValue(k, "$path{key:$idx}", sensitive, seen, leaves)
            walkValue(v, "$path{$k}", sensitive, seen, leaves)
        }
    }

    private fun walkObject(
        instance: Any,
        type: Class<*>,
        path: String,
        insideSensitive: Boolean,
        seen: MutableSet<Any>,
        leaves: MutableList<SensitiveLeaf>,
    ) {
        val sensitiveProps = sensitivePropertiesOf(type)
        val visitedFieldNames = HashSet<String>()
        generateSequence<Class<*>>(type) { it.superclass }
            .takeWhile { !isPlatformPackage(it) }
            .forEach { current ->
                walkFields(current, instance, path, insideSensitive, sensitiveProps, visitedFieldNames, seen, leaves)
                walkGetters(current, instance, path, insideSensitive, sensitiveProps, visitedFieldNames, seen, leaves)
            }
    }

    @Suppress("LongParameterList")
    private fun walkFields(
        current: Class<*>,
        instance: Any,
        path: String,
        insideSensitive: Boolean,
        sensitiveProps: Set<String>,
        visitedFieldNames: MutableSet<String>,
        seen: MutableSet<Any>,
        leaves: MutableList<SensitiveLeaf>,
    ) {
        for (field in current.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.isSynthetic) continue
            val fieldValue = runCatching {
                field.isAccessible = true
                field.get(instance)
            }.getOrNull() ?: continue
            visitedFieldNames += field.name
            val memberSensitive = insideSensitive || isSensitiveElement(field) || field.name in sensitiveProps
            walkValue(fieldValue, "$path.${field.name}", memberSensitive, seen, leaves)
        }
    }

    @Suppress("LongParameterList")
    private fun walkGetters(
        current: Class<*>,
        instance: Any,
        path: String,
        insideSensitive: Boolean,
        sensitiveProps: Set<String>,
        visitedFieldNames: Set<String>,
        seen: MutableSet<Any>,
        leaves: MutableList<SensitiveLeaf>,
    ) {
        for (method in current.declaredMethods) {
            if (!isGetter(method)) continue
            val propName = getterPropertyName(method.name)
            if (propName in visitedFieldNames) continue
            val memberSensitive = insideSensitive || isSensitiveElement(method) || propName in sensitiveProps
            if (!memberSensitive) continue
            val getterValue = runCatching {
                method.isAccessible = true
                method.invoke(instance)
            }.getOrNull() ?: continue
            walkValue(getterValue, "$path.$propName", insideSensitive = true, seen, leaves)
        }
    }

    /**
     * Internal names of properties of [type] marked `@Sensitive` on any Jackson-visible member (field, getter, setter,
     * or constructor parameter).
     */
    private fun sensitivePropertiesOf(type: Class<*>): Set<String> = buildSet {
        val deserConfig = StateJson.mapper.deserializationConfig()
        val serConfig = StateJson.mapper.serializationConfig()
        val javaType = StateJson.mapper.typeFactory.constructType(type)
        val deserIntrospector = deserConfig.classIntrospectorInstance()
        val deserDesc = deserIntrospector.introspectForDeserialization(
            javaType,
            deserIntrospector.introspectClassAnnotations(javaType),
        )
        val serIntrospector = serConfig.classIntrospectorInstance()
        val serDesc = serIntrospector.introspectForSerialization(
            javaType,
            serIntrospector.introspectClassAnnotations(javaType),
        )
        for (prop in deserDesc.findProperties() + serDesc.findProperties()) {
            val members: List<AnnotatedMember> = listOfNotNull(prop.field, prop.getter, prop.setter) +
                prop.constructorParameters.asSequence().toList()
            if (members.any(::isSensitiveMember)) {
                add(prop.internalName)
            }
        }
    }

    private fun isSensitiveMember(member: AnnotatedMember): Boolean =
        hasSensitiveAnnotation(member.annotations().toList())

    private fun findLeaks(
        node: JsonNode,
        path: String,
        sensitives: List<SensitiveLeaf>,
        problems: MutableList<String>,
    ) {
        when {
            node.isString -> {
                val text = node.asString()
                for (leaf in sensitives) {
                    if (leaf.foundIn(text)) {
                        problems += "$path: sensitive value from ${leaf.sourcePath} leaked into redacted JSON"
                    }
                }
            }
            node.isObject -> {
                node.properties().forEach { (key, child) ->
                    val childPath = "$path.$key"
                    for (leaf in sensitives) {
                        if (leaf.foundIn(key)) {
                            problems += "$childPath: sensitive value from ${leaf.sourcePath} leaked as object key"
                        }
                    }
                    findLeaks(child, childPath, sensitives, problems)
                }
            }
            node.isArray -> {
                for (i in 0 until node.size()) {
                    findLeaks(node.get(i), "$path[$i]", sensitives, problems)
                }
            }
        }
    }

    private fun isGetter(method: Method): Boolean =
        !Modifier.isStatic(method.modifiers) &&
            !method.isSynthetic &&
            method.parameterCount == 0 &&
            method.returnType != Void.TYPE &&
            (
                (method.name.startsWith("get") && method.name.length > 3) ||
                    (method.name.startsWith("is") && method.name.length > 2)
                )

    private fun getterPropertyName(methodName: String): String =
        if (methodName.startsWith("get")) {
            methodName[3].lowercaseChar() + methodName.substring(4)
        } else {
            methodName
        }

    private fun isSensitiveType(type: Class<*>): Boolean {
        if (isPlatformPackage(type)) return false
        return generateSequence<Class<*>>(type) { it.superclass }.any(::isSensitiveElement) ||
            type.interfaces.any(::isSensitiveType)
    }

    private fun isSensitiveElement(element: AnnotatedElement): Boolean =
        hasSensitiveAnnotation(element.annotations.asList())

    private fun hasSensitiveAnnotation(annotations: List<Annotation>): Boolean = annotations.any { annotation ->
        annotation is Sensitive || annotation.annotationClass.java.isAnnotationPresent(Sensitive::class.java)
    }

    private fun isPlatformPackage(type: Class<*>): Boolean =
        PLATFORM_PREFIXES.any { type.name.startsWith(it) }

    private companion object {
        val PLATFORM_PREFIXES = listOf(
            "java.",
            "javax.",
            "jakarta.",
            "kotlin.",
            "tools.jackson.",
            "com.fasterxml.",
            "sun.",
            "jdk.",
        )
    }
}
