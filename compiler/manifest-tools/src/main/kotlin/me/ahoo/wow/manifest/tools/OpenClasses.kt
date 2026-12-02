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

import me.ahoo.wow.api.query.annotation.Sensitive
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.node.ObjectNode

/**
 * A class Jackson writes more of than its properties: the entries of an any-getter's map (`@JsonAnyGetter`, on a
 * method, a property's getter or its field) beside them, or the attributes and virtual properties of `@JsonAppend`,
 * which a writer supplies. Its schema allows additional properties of any value (`additionalProperties: true`),
 * whether or not it declares properties ([describe]): Wow reads a class's schema without it as closed
 * (`ManifestSchemaReader` of `wow-query`), which a masked read answers only the properties of, while JSON Schema reads
 * it as it reads their absence, so the compatibility gate sees no change.
 *
 * The property whose place the any-getter's entries take in what Wow's JSON writes ([WrittenProperties.anyGetterPlace]),
 * a key it never writes, is no property of the schema ([isAnyGetterPlace], #7761), and a query mark on it or on the
 * any-getter fails the generation ([marked]): the entries are under keys the schema does not declare, so no read would
 * mask them and no query would name them by the mark.
 */
internal object OpenClasses {
    private const val TYPE = "type"
    private const val OBJECT = "object"

    /** What an author does of a query mark on an any-getter ([marked]). */
    const val MARKS_REMEDY: String =
        "Wow's JSON writes the any-getter's entries beside the class's properties, under keys its schema does not " +
            "declare, so no read masks them and no query names them by the mark: hold such a value in a property " +
            "of its own, or drop the mark."

    /** Whether [attributes] are an object schema's: of properties, or of none but an any-getter's entries. */
    fun isObject(attributes: ObjectNode): Boolean =
        attributes.has(SchemaShapes.PROPERTIES) || attributes.path(TYPE).stringValue(null) == OBJECT

    /**
     * Opens the object schema [attributes] of [type], which [description] describes and whose any-getter takes the
     * place of the property [anyGetterPlace], when Jackson writes more of it than its properties; fails on a query mark
     * on the any-getter ([marked]).
     */
    fun describe(attributes: ObjectNode, type: Class<*>, description: BeanDescription, anyGetterPlace: String?) {
        val marks = marked(description, anyGetterPlace)
        check(marks.isEmpty()) {
            "Query marks on the any-getter of ${type.name}: ${marks.joinToString(", ")}. $MARKS_REMEDY"
        }
        if (description.findAnyGetter() != null || description.classInfo.hasAnnotation(JsonAppend::class.java)) {
            attributes.put(SchemaShapes.ADDITIONAL_PROPERTIES, true)
        }
    }

    /**
     * Whether the property of the field [declaredName] of the class [description] describes is [anyGetterPlace], the
     * one whose place its any-getter's entries take: the field, its getter or a method of its name being the
     * any-getter, Wow's JSON writes no key of it.
     */
    fun isAnyGetterPlace(declaredName: String, description: BeanDescription, anyGetterPlace: String?): Boolean {
        anyGetterPlace ?: return false
        val property = description.findProperties().firstOrNull { it.internalName == declaredName }
        return property?.name == anyGetterPlace
    }

    /**
     * The query marks (the annotations of `wow-query-api`, or one that carries `@Sensitive`) on the any-getter of the
     * class [description] describes and on the property named [place], whose place its entries take: each as
     * `@Mark on member`, the member by its property's name, else its own. Empty when the class has no any-getter.
     */
    private fun marked(description: BeanDescription, place: String?): List<String> {
        val anyGetter = description.findAnyGetter() ?: return emptyList()
        val property = place?.let { name -> description.findProperties().firstOrNull { it.name == name } }
        val members = listOf(anyGetter) + listOfNotNull(property?.field, property?.getter)
        return members.distinctBy { it.annotated }.flatMap { member ->
            member.annotated.annotations.filter(::isQueryMark)
                .map { "@${it.annotationClass.java.simpleName} on ${property?.name ?: member.name}" }
        }.distinct()
    }

    private fun isQueryMark(annotation: Annotation): Boolean {
        val type = annotation.annotationClass.java
        return type.packageName == QUERY_MARKS || type.isAnnotationPresent(Sensitive::class.java)
    }

    private val QUERY_MARKS = Sensitive::class.java.packageName
}
