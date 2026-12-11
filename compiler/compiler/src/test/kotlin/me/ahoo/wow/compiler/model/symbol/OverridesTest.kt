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

package me.ahoo.wow.compiler.model.symbol

import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeReference
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Origin
import me.ahoo.test.asserts.assert
import me.ahoo.wow.compiler.model.fake
import me.ahoo.wow.compiler.model.fakeName
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy

/**
 * Defensive KSP symbol-graph tests for [allSupertypesBfs], [declarations] and [declarationsIn] in `Overrides.kt`
 * covering malformed hierarchies (cycles, duplicate supertypes, top-level overrides, unresolved parameter types).
 */
class OverridesTest {
    @Test
    fun `allSupertypesBfs terminates on direct and transitive cycles and deduplicates supertypes`() {
        val superTypesOf = mutableMapOf<String, List<KSClassDeclaration>>()
        val a = fakeClass("A", ClassKind.CLASS) { superTypesOf["A"].orEmpty() }
        val b = fakeClass("B", ClassKind.INTERFACE) { superTypesOf["B"].orEmpty() }
        val c = fakeClass("C", ClassKind.INTERFACE) { superTypesOf["C"].orEmpty() }
        // Direct self-cycle (A -> A), duplicate direct supertype (B, B), and transitive cycle (B -> A, B -> C, C -> B).
        superTypesOf["A"] = listOf(a, b, b)
        superTypesOf["B"] = listOf(a, c)
        superTypesOf["C"] = listOf(b, c)

        a.allSupertypesBfs().map { it.simpleName.asString() }.assert().containsExactly("B", "C")
    }

    @Test
    fun `declarations handles top-level override property and function with no parent class`() {
        val topProperty = fakeProperty(
            name = "orphanProp",
            parent = null,
            modifiers = setOf(Modifier.OVERRIDE),
        )
        topProperty.declarations().toList().assert().containsExactly(topProperty)

        val topFunction = fakeFunction(
            name = "orphanFn",
            parent = null,
            modifiers = setOf(Modifier.OVERRIDE),
        )
        topFunction.declarations().toList().assert().containsExactly(topFunction)
    }

    @Test
    fun `declarations deduplicates duplicate direct supertypes and matches unresolved parameter types`() {
        val superDecls = mutableListOf<KSDeclaration>()
        val superIface = fakeClass(
            name = "SuperIface",
            kind = ClassKind.INTERFACE,
            declarations = { superDecls },
        ) { emptyList() }
        val superProp = fakeProperty(name = "mobile", parent = superIface)
        val localParamType = fakeType(qualifiedName = null, simpleName = "Local")
        val namedParamType = fakeType(qualifiedName = "sample.Named", simpleName = "Named")
        val superFnLocal =
            fakeFunction(name = "handle", parent = superIface, parameters = listOf(fakeParam(localParamType)))
        val superFnNamed =
            fakeFunction(name = "handle", parent = superIface, parameters = listOf(fakeParam(namedParamType)))
        superDecls += listOf(superProp, superFnLocal, superFnNamed)

        val childDecls = mutableListOf<KSDeclaration>()
        // Duplicate direct supertype exercises the `seenTypes.add(...)` false branch on direct supertypes.
        val child = fakeClass(
            name = "Child",
            kind = ClassKind.CLASS,
            declarations = { childDecls },
        ) { listOf(superIface, superIface) }
        val childProp = fakeProperty(name = "mobile", parent = child, modifiers = setOf(Modifier.OVERRIDE))
        val childFnLocal = fakeFunction(
            name = "handle",
            parent = child,
            modifiers = setOf(Modifier.OVERRIDE),
            parameters = listOf(fakeParam(localParamType)),
        )
        val childFnNamed = fakeFunction(
            name = "handle",
            parent = child,
            modifiers = setOf(Modifier.OVERRIDE),
            parameters = listOf(fakeParam(namedParamType)),
        )
        childDecls += listOf(childProp, childFnLocal, childFnNamed)

        childProp.declarations().toList().assert().containsExactly(childProp, superProp)
        // `childFnLocal` matches `superFnLocal` (both null qualifiedName) and rejects `superFnNamed`.
        childFnLocal.declarations().toList().assert().containsExactly(childFnLocal, superFnLocal)
        // `childFnNamed` rejects `superFnLocal` (null != "sample.Named") and matches `superFnNamed`.
        childFnNamed.declarations().toList().assert().containsExactly(childFnNamed, superFnNamed)
    }

    private inline fun <reified T : Any> symbolFake(
        label: String,
        crossinline answer: (String) -> Any?,
    ): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, args ->
        when (method.name) {
            "equals" -> proxy === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> label
            else -> answer(method.name)
        }
    } as T

    private fun fakeClass(
        name: String,
        kind: ClassKind,
        declarations: () -> List<KSDeclaration> = { emptyList() },
        supertypes: () -> List<KSClassDeclaration>,
    ): KSClassDeclaration = symbolFake("class:$name") { method ->
        when (method) {
            "getSimpleName" -> fakeName(name)
            "getPackageName" -> fakeName("sample")
            "getQualifiedName" -> fakeName("sample.$name")
            "getParentDeclaration" -> null
            "getClassKind" -> kind
            "getModifiers" -> emptySet<Modifier>()
            "getOrigin" -> Origin.KOTLIN
            "getSuperTypes" -> supertypes().asSequence().map { target -> fakeTypeRef(fakeTypeOf(target)) }
            "getDeclarations" -> declarations().asSequence()
            else -> error("Unexpected KSClassDeclaration.$method")
        }
    }

    private fun fakeProperty(
        name: String,
        parent: KSClassDeclaration?,
        modifiers: Set<Modifier> = emptySet(),
    ): KSPropertyDeclaration = symbolFake("prop:${parent?.simpleName?.asString()}.$name") { method ->
        when (method) {
            "getSimpleName" -> fakeName(name)
            "getParentDeclaration" -> parent
            "getModifiers" -> modifiers
            "getOrigin" -> Origin.KOTLIN
            "getExtensionReceiver" -> null
            "findOverridee" -> null
            else -> error("Unexpected KSPropertyDeclaration.$method")
        }
    }

    private fun fakeFunction(
        name: String,
        parent: KSClassDeclaration?,
        modifiers: Set<Modifier> = emptySet(),
        parameters: List<KSValueParameter> = emptyList(),
    ): KSFunctionDeclaration = symbolFake("fn:${parent?.simpleName?.asString()}.$name") { method ->
        when (method) {
            "getSimpleName" -> fakeName(name)
            "getParentDeclaration" -> parent
            "getModifiers" -> modifiers
            "getOrigin" -> Origin.KOTLIN
            "getParameters" -> parameters
            "getExtensionReceiver" -> null
            "findOverridee" -> null
            else -> error("Unexpected KSFunctionDeclaration.$method")
        }
    }

    private fun fakeParam(type: KSType): KSValueParameter = fake { method ->
        when (method) {
            "getType" -> fakeTypeRef(type)
            else -> error("Unexpected KSValueParameter.$method")
        }
    }

    private fun fakeTypeRef(type: KSType): KSTypeReference = fake { method ->
        when (method) {
            "resolve" -> type
            else -> error("Unexpected KSTypeReference.$method")
        }
    }

    private fun fakeTypeOf(declaration: KSDeclaration): KSType = fake { method ->
        when (method) {
            "getDeclaration" -> declaration
            else -> error("Unexpected KSType.$method")
        }
    }

    private fun fakeType(qualifiedName: String?, simpleName: String): KSType {
        val decl: KSDeclaration = fake { method ->
            when (method) {
                "getQualifiedName" -> qualifiedName?.let(::fakeName)
                "getSimpleName" -> fakeName(simpleName)
                else -> error("Unexpected KSDeclaration.$method")
            }
        }
        return fakeTypeOf(decl)
    }
}
