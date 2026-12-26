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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.compiler.model.symbol.JacksonAnnotationKinds
import me.ahoo.wow.compiler.model.symbol.JacksonLeafTypes
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import org.junit.jupiter.api.Test

/**
 * Each site that now reads its side's rows decides as it did: the lists the rows replaced, as they were written, are
 * held equal to what the rows give each site. The literals live here while the rows are new; a later change to a row
 * changes what a site decides, and is made here too.
 */
class ContractShapesSitesTest {
    @Test
    fun `the Manifest tools' package lists are the lists their nine sites spelled out`() {
        // QueryKeywords, MapKeys, TypeArguments, WireTypes, WriteOnlyAttributes, WriteOnlyMarks, SchemaOverrides.
        WrittenShapes.PLATFORM_PACKAGES.assert().containsExactly("java.", "javax.", "kotlin.")
        // WrittenPlaces, UnwrittenReads.
        WrittenShapes.UNWALKED_PACKAGES.assert().containsExactly("java.", "javax.", "kotlin.", "tools.jackson.")
        // SchemaOverrides.
        WrittenShapes.JACKSON_2_TREE.assert().isEqualTo("com.fasterxml.jackson.databind.JsonNode")
    }

    @Test
    fun `the compiler's type rows are the sets QueryBeans spelled out`() {
        JacksonLeafTypes.LEAF_SUPERTYPES.keys.assert().containsExactlyInAnyOrderElementsOf(
            setOf(
                "kotlin.collections.Collection", "java.util.Collection",
                "kotlin.collections.Map", "java.util.Map",
                "kotlin.collections.Map.Entry", "java.util.Map.Entry",
                "kotlin.CharSequence", "java.lang.CharSequence",
                "kotlin.Number", "java.lang.Number",
                "kotlin.Throwable", "java.lang.Throwable",
                "java.util.Date", "java.util.Calendar", "java.util.TimeZone",
                "java.util.stream.BaseStream", "java.nio.ByteBuffer", "java.nio.file.Path", "java.nio.charset.Charset",
                "java.net.InetAddress", "java.net.InetSocketAddress", "java.lang.ClassLoader",
                "java.util.Optional", "java.util.concurrent.atomic.AtomicReference",
                "tools.jackson.databind.JsonNode", "tools.jackson.core.TreeNode", "tools.jackson.databind.JacksonSerializable",
                "com.fasterxml.jackson.databind.JsonNode", "com.fasterxml.jackson.core.TreeNode",
                "com.fasterxml.jackson.databind.JsonSerializable",
            ),
        )
        JacksonLeafTypes.WOW_WRITTEN.keys.assert().containsExactlyInAnyOrder(
            "me.ahoo.wow.api.aggregate.AggregateRef",
            "me.ahoo.wow.spi.log.Transport",
            "me.ahoo.wow.spi.state.PublishedState",
            "me.ahoo.wow.spi.state.StateEventPayload",
        )
        JacksonLeafTypes.PLATFORM_PACKAGES.assert().containsExactly("kotlin.", "java.", "javax.")
    }

    @Test
    fun `the compiler's annotation rows keep their kinds, and the one row added keeps what the fallback gave`() {
        val kinds = JacksonAnnotationKinds.TABLE.mapValues { (_, row) -> "${row.onClass} ${row.onMember}" }
        // A Jackson annotation without a row was LEAF LEAF; Jackson 2.22's JsonApplyView now has that row.
        kinds.assert().isEqualTo(BEFORE + ("${A}JsonApplyView" to "LEAF LEAF"))
    }

    private companion object {
        const val A = "com.fasterxml.jackson.annotation."
        const val D = "tools.jackson.databind.annotation."

        /** The compiler's table before the shape column: each annotation's kind on a class and on a member. */
        val BEFORE = mapOf(
            "${A}JacksonAnnotation" to "NEUTRAL NEUTRAL",
            "${A}JacksonAnnotationsInside" to "READ READ",
            "${A}JacksonInject" to "NEUTRAL NEUTRAL",
            "${A}JsonAlias" to "NEUTRAL NEUTRAL",
            "${A}JsonAnyGetter" to "READ READ",
            "${A}JsonAnySetter" to "NEUTRAL SKIP",
            "${A}JsonAutoDetect" to "LEAF LEAF",
            "${A}JsonBackReference" to "LEAF SKIP",
            "${A}JsonClassDescription" to "NEUTRAL NEUTRAL",
            "${A}JsonCreator" to "NEUTRAL NEUTRAL",
            "${A}JsonDeserializeAs" to "NEUTRAL NEUTRAL",
            "${A}JsonEnumDefaultValue" to "NEUTRAL NEUTRAL",
            "${A}JsonFilter" to "LEAF VALUE",
            "${A}JsonFormat" to "LEAF VALUE",
            "${A}JsonGetter" to "LEAF SKIP",
            "${A}JsonIdentityInfo" to "LEAF VALUE",
            "${A}JsonIdentityReference" to "LEAF VALUE",
            "${A}JsonIgnore" to "READ READ",
            "${A}JsonIgnoreProperties" to "READ VALUE",
            "${A}JsonIgnoreType" to "READ NEUTRAL",
            "${A}JsonInclude" to "NEUTRAL NEUTRAL",
            "${A}JsonIncludeProperties" to "LEAF VALUE",
            "${A}JsonKey" to "NEUTRAL NEUTRAL",
            "${A}JsonManagedReference" to "NEUTRAL NEUTRAL",
            "${A}JsonMerge" to "NEUTRAL NEUTRAL",
            "${A}JsonProperty" to "NEUTRAL READ",
            "${A}JsonPropertyDescription" to "NEUTRAL NEUTRAL",
            "${A}JsonPropertyOrder" to "NEUTRAL NEUTRAL",
            "${A}JsonRawValue" to "LEAF VALUE",
            "${A}JsonRootName" to "NEUTRAL NEUTRAL",
            "${A}JsonSerializeAs" to "LEAF VALUE",
            "${A}JsonSetter" to "NEUTRAL NEUTRAL",
            "${A}JsonSubTypes" to "READ VALUE",
            "${A}JsonTypeId" to "LEAF SKIP",
            "${A}JsonTypeInfo" to "READ VALUE",
            "${A}JsonTypeName" to "NEUTRAL NEUTRAL",
            "${A}JsonUnwrapped" to "LEAF SKIP",
            "${A}JsonValue" to "LEAF LEAF",
            "${A}JsonView" to "NEUTRAL NEUTRAL",
            "${D}EnumNaming" to "NEUTRAL NEUTRAL",
            "${D}JacksonStdImpl" to "NEUTRAL NEUTRAL",
            "${D}JsonAppend" to "NEUTRAL NEUTRAL",
            "${D}JsonDeserialize" to "NEUTRAL NEUTRAL",
            "${D}JsonNaming" to "READ NEUTRAL",
            "${D}JsonPOJOBuilder" to "NEUTRAL NEUTRAL",
            "${D}JsonSerialize" to "LEAF VALUE",
            "${D}JsonTypeIdResolver" to "LEAF VALUE",
            "${D}JsonTypeResolver" to "LEAF VALUE",
            "${D}JsonValueInstantiator" to "NEUTRAL NEUTRAL",
            "java.beans.ConstructorProperties" to "NEUTRAL NEUTRAL",
            "java.beans.Transient" to "NEUTRAL SKIP",
            "kotlin.Metadata" to "NEUTRAL NEUTRAL",
            "kotlin.jvm.JvmInline" to "LEAF NEUTRAL",
            "kotlin.jvm.JvmField" to "NEUTRAL NEUTRAL",
            "kotlin.jvm.JvmName" to "NEUTRAL SKIP",
            "kotlin.jvm.JvmSynthetic" to "NEUTRAL SKIP",
            "kotlin.jvm.Transient" to "NEUTRAL SKIP",
        )
    }
}
