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

package me.ahoo.wow.manifest.tools.schema

import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import me.ahoo.wow.manifest.tools.model.DeclaredProperties
import me.ahoo.wow.manifest.tools.model.OverriddenMembers
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.introspect.AnnotatedField
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.Method

/**
 * A class Jackson writes more of than its properties: the entries of an any-getter's map (`@JsonAnyGetter`, on a
 * method, a property's getter or its field) beside them, or the attributes and virtual properties of `@JsonAppend`,
 * which a writer supplies. Its schema allows additional properties of any value (`additionalProperties: true`),
 * whether or not it declares properties, where it says nothing yet of them: a value schema a map subclass's schema or a
 * declared one holds stays ([describe]). Wow reads a class's schema without it as closed (`SensitiveSchemas.closes`,
 * `ManifestSchemaReader` of `wow-query`, and [SchemaCompatibility]), so a class that stops being open breaks inputs
 * and stored records, and one that becomes open breaks output readers.
 *
 * The property whose place the any-getter's entries take in what Wow's JSON writes ([DeclaredProperties.anyGetterPlace]),
 * a key it never writes, is no property of the schema ([isAnyGetterPlace], #7761), and a query mark on it or on the
 * any-getter fails the generation ([marked]): the entries are under keys the schema does not declare, so no read would
 * mask them and no query would name them by the mark. For the same reason a sensitive value among the values of the
 * any-getter's map, by their declared type at any depth, fails the generation ([AnyGetterValues], #7771): a read takes
 * an entry as a value of unknown kind and leaves it as stored. A value declared `Any?`, an interface, an abstract or
 * open class with no listed subtypes, or a sealed type with no type id is read as declared, so a sensitive value a
 * subtype holds at run time is not seen.
 */
internal object OpenClasses {
    private const val TYPE = "type"
    private const val OBJECT = "object"

    /** What an author does of a query mark on an any-getter ([marked]). */
    const val MARKS_REMEDY: String =
        "Wow's JSON writes the any-getter's entries beside the class's properties, under keys its schema does not " +
            "declare, so no read masks them and no query names them by the mark: hold such a value in a property " +
            "of its own, or drop the mark."

    /** What an author does of a query mark on the property an any-getter method takes the place of ([marked]). */
    const val REPLACED_REMEDY: String =
        "Rename the any-getter's method or the property, so that Wow's JSON writes the property, or drop the mark."

    /** Whether [attributes] are an object schema's: of properties, or of none but an any-getter's entries. */
    fun isObject(attributes: ObjectNode): Boolean =
        attributes.has(SchemaShapes.PROPERTIES) || attributes.path(TYPE).stringValue(null) == OBJECT

    /**
     * Opens the object schema [attributes] of [type], which [description] describes, when Jackson writes more of it than
     * its properties and the schema says nothing yet of other properties: a value schema already there (a map's, a
     * declared one) stays. Fails on a query mark on the any-getter ([marked]). Wow's writer is asked here where the
     * any-getter's entries go ([anyGetterPlace]) only of a class that has one; the generator's check of the computed
     * properties asks it of every class that has a getter ([DeclaredProperties.names]).
     */
    fun describe(attributes: ObjectNode, type: Class<*>, description: BeanDescription, anyGetterPlace: () -> String?) {
        val anyGetter = description.findAnyGetter()
        if (anyGetter != null) {
            val marks = marked(description, anyGetter, anyGetterPlace())
            check(marks.isEmpty()) {
                val remedy = if (marks.any { it.endsWith(REPLACED) }) REPLACED_REMEDY else MARKS_REMEDY
                "Query marks on the any-getter of ${type.name}: ${marks.joinToString(", ")}. $remedy"
            }
        }
        val more = anyGetter != null || description.classInfo.hasAnnotation(JsonAppend::class.java)
        if (more && !attributes.has(SchemaShapes.ADDITIONAL_PROPERTIES)) {
            attributes.put(SchemaShapes.ADDITIONAL_PROPERTIES, true)
        }
    }

    /**
     * Whether the property of the field [declaredName] of the class [description] describes is [anyGetterPlace], the
     * one whose place its any-getter's entries take: the field, its getter or a method of its name being the
     * any-getter, Wow's JSON writes no key of it. The writer is asked only of a class that has an any-getter.
     */
    fun isAnyGetterPlace(declaredName: String, description: BeanDescription, anyGetterPlace: () -> String?): Boolean {
        description.findAnyGetter() ?: return false
        val place = anyGetterPlace() ?: return false
        return description.findProperties().any { it.internalName == declaredName && it.name == place }
    }

    /**
     * The query marks (the annotations of `wow-query-api`, or one that carries `@Sensitive`) on [anyGetter], the class's
     * any-getter, and on the property named [place] whose place its entries take, as the generator reads a property's
     * marks ([QueryFieldKeywords]): on its field and getter, and on the members of its supertypes they override
     * ([OverriddenMembers]). Each is `@Mark on member`, a repeated mark by its own name; a property a method of its
     * name replaces is said to be one Wow's JSON does not write ([REPLACED]).
     */
    private fun marked(description: BeanDescription, anyGetter: AnnotatedMember, place: String?): List<String> {
        val property = place?.let { name -> description.findProperties().firstOrNull { it.name == name } }
        // A method of the place's name, not its getter: the property is written by neither, its key never.
        val replaced = property != null && anyGetter is AnnotatedMethod &&
            property.getter?.annotated != anyGetter.annotated && property.field?.annotated != anyGetter.annotated
        val own = marksOf(listOf(anyGetter), anyGetter.name, anyGetter.name.takeIf { anyGetter is AnnotatedField })
            .map { "$it on ${property?.takeUnless { replaced }?.name ?: anyGetter.name}" }
        val held = property?.let { marksOf(listOfNotNull(it.field, it.getter), it.name, it.field?.name) }.orEmpty()
            .map { mark -> "$mark on ${property!!.name}" + if (replaced) REPLACED else "" }
        return (own + held).distinct()
    }

    /**
     * The query marks on [members] and on the members of supertypes that each getter among them overrides, the
     * property [name] backed by the field [field]: each by its name, `@Sensitive`.
     */
    private fun marksOf(members: List<AnnotatedMember>, name: String, field: String?): List<String> =
        members.flatMap { member ->
            val element = member.annotated
            val overridden = (element as? Method)?.let { getter ->
                OverriddenMembers.of(getter.declaringClass, getter, field, name).flatMap { it.annotations }
            }.orEmpty()
            element.annotations.asList() + overridden
        }.filter(::isQueryMark).map { "@${markName(it)}" }.distinct()

    /** The name of [annotation]'s class, or of the annotation a repeated mark's container holds (`@QueryIndex`). */
    private fun markName(annotation: Annotation): String {
        val type = annotation.annotationClass.java
        val repeated = type.declaredMethods.firstOrNull {
            it.name == VALUE && it.returnType.componentType?.isAnnotation == true
        }
        return (repeated?.returnType?.componentType ?: type).simpleName
    }

    private fun isQueryMark(annotation: Annotation): Boolean {
        val type = annotation.annotationClass.java
        return type.packageName == QUERY_MARKS || type.isAnnotationPresent(Sensitive::class.java)
    }

    private const val VALUE = "value"
    private const val REPLACED = ", whose key Wow's JSON does not write, the any-getter's entries taking its place"

    private val QUERY_MARKS = Sensitive::class.java.packageName
}
