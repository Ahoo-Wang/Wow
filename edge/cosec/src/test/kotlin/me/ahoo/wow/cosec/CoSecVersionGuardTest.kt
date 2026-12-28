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

package me.ahoo.wow.cosec

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

/** Startup fail-fast checks verifying CoSec `>= 8.1.0` and required credential API surface (#11542). */
class CoSecVersionGuardTest {
    @Test
    fun `default classpath satisfies CoSec minimum version and API surface`() {
        CoSecVersionGuard.verifyDefault()
        CoSecVersionGuard.verify()
        CoSecCallerResolver()
    }

    @Test
    fun `version comparison accepts 8_1_0 or newer and rejects older versions`() {
        listOf(
            "8.1.0",
            "8.1.2",
            "8.1.1-SNAPSHOT",
            "8.1.0+build.42",
            "8.2.0",
            "8.10.0",
            "9.0.0",
            "dev-local",
            "99999999999999999999.1.0",
            "8.99999999999999999999.0",
            "8.1.99999999999999999999",
        ).forEach { version ->
            CoSecVersionGuard.isSupportedVersion(version).assert().describedAs(version).isTrue()
        }

        listOf(
            "7.9.9",
            "8.0",
            "8.0.0",
            "8.0.1",
            "8.0.99",
            "8.0.0-beta.8",
            "8.0.0-alpha.4",
            "8.1.0-alpha.1",
            "8.1.0-rc.1",
        ).forEach { version ->
            CoSecVersionGuard.isSupportedVersion(version).assert().describedAs(version).isFalse()
            val error = assertThrows<IllegalStateException> {
                CoSecVersionGuard.verify(versionOf = { _, _ -> version })
            }
            error.message.assert().describedAs(version)
                .contains("wow-cosec requires CoSec >= 8.1.0")
                .contains(version)
        }
    }

    @Test
    fun `absent or blank manifest version falls back to API surface probe without false failure`() {
        CoSecVersionGuard.verify(versionOf = { _, _ -> null })
        CoSecVersionGuard.verify(versionOf = { _, _ -> "   " })
    }

    @Test
    fun `mixed CoSec module versions fail fast when any probed module is older than 8_1_0`() {
        val error = assertThrows<IllegalStateException> {
            CoSecVersionGuard.verify(
                versionOf = { clazz, _ ->
                    if (clazz.name == CoSecVersionGuard.AUTHENTICATED_PRINCIPAL_CLASS) "8.0.1" else "8.1.2"
                },
            )
        }
        error.message.assert()
            .contains("wow-cosec requires CoSec >= 8.1.0")
            .contains("8.0.1")
            .contains(CoSecVersionGuard.AUTHENTICATED_PRINCIPAL_CLASS)
    }

    @Test
    fun `flattened application jar with app Implementation-Version passes startup guard`(@TempDir dir: Path) {
        val allClasses = WOW_COSEC_GUARD_CLASSES + COSEC_PROBED_CLASSES
        listOf("my-service" to "3.4.1", "runtime" to "3.4.1").forEach { (title, version) ->
            val jar = buildJar(dir.resolve("flattened-$title.jar"), title, version, allClasses)
            isolatedLoader(arrayOf(jar.toUri().toURL()), ownedNames = allClasses).use { loader ->
                val resolverClass = loader.loadClass(CoSecCallerResolver::class.java.name)
                resolverClass.getDeclaredConstructor().newInstance().assert().isNotNull()
            }
        }
    }

    @Test
    fun `separate CoSec jar stating 8_0_1 fails fast while non-CoSec shaded jar falls back to API probes`(
        @TempDir dir: Path,
    ) {
        val wowJar = buildJar(dir.resolve("wow-cosec.jar"), "wow-cosec", "10.0.0", WOW_COSEC_GUARD_CLASSES)
        val oldCoSecJar = buildJar(
            dir.resolve("cosec-runtime-8.0.1.jar"),
            "runtime",
            "8.0.1",
            listOf(CoSecVersionGuard.REQUEST_SECURITY_CLASS, CoSecVersionGuard.REQUEST_SECURITY_COMPANION_CLASS),
        )
        val owned = WOW_COSEC_GUARD_CLASSES + listOf(
            CoSecVersionGuard.REQUEST_SECURITY_CLASS,
            CoSecVersionGuard.REQUEST_SECURITY_COMPANION_CLASS,
        )
        isolatedLoader(arrayOf(wowJar.toUri().toURL(), oldCoSecJar.toUri().toURL()), ownedNames = owned).use { loader ->
            val resolverClass = loader.loadClass(CoSecCallerResolver::class.java.name)
            val failure = assertThrows<InvocationTargetException> {
                resolverClass.getDeclaredConstructor().newInstance()
            }
            failure.targetException.assert().isInstanceOf(IllegalStateException::class.java)
            failure.targetException.message.assert()
                .contains("wow-cosec requires CoSec >= 8.1.0")
                .contains("8.0.1")
                .contains(CoSecVersionGuard.REQUEST_SECURITY_CLASS)
        }

        val foreignTitleJar = buildJar(
            dir.resolve("custom-deps.jar"),
            "custom-app-deps",
            "3.4.1",
            listOf(CoSecVersionGuard.REQUEST_SECURITY_CLASS, CoSecVersionGuard.REQUEST_SECURITY_COMPANION_CLASS),
        )
        isolatedLoader(
            arrayOf(wowJar.toUri().toURL(), foreignTitleJar.toUri().toURL()),
            ownedNames = owned,
        ).use { loader ->
            val resolverClass = loader.loadClass(CoSecCallerResolver::class.java.name)
            resolverClass.getDeclaredConstructor().newInstance().assert().isNotNull()
        }
    }

    @Test
    fun `CoSecCallerResolver constructor invokes guard on every failed attempt without caching failure`() {
        val parent = CoSecCallerResolver::class.java.classLoader
        val childFirst = object : ClassLoader(parent) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name == CoSecVersionGuard.CREDENTIAL_KIND_CLASS) {
                    throw ClassNotFoundException(name)
                }
                if (name in WOW_COSEC_GUARD_CLASSES) {
                    val loaded = findLoadedClass(name) ?: run {
                        val bytes = checkNotNull(parent.getResourceAsStream(name.replace('.', '/') + ".class"))
                            .use { it.readAllBytes() }
                        defineClass(name, bytes, 0, bytes.size)
                    }
                    if (resolve) resolveClass(loaded)
                    return loaded
                }
                return super.loadClass(name, resolve)
            }
        }
        val resolverClass = childFirst.loadClass(CoSecCallerResolver::class.java.name)
        val constructor = resolverClass.getDeclaredConstructor()
        repeat(2) { attempt ->
            val failure = assertThrows<InvocationTargetException> { constructor.newInstance() }
            failure.targetException.assert().describedAs("attempt $attempt")
                .isInstanceOf(IllegalStateException::class.java)
            failure.targetException.message.assert().describedAs("attempt $attempt")
                .contains("wow-cosec requires CoSec >= 8.1.0")
                .contains(CoSecVersionGuard.CREDENTIAL_KIND_CLASS)
            failure.targetException.cause.assert().describedAs("attempt $attempt")
                .isInstanceOf(ClassNotFoundException::class.java)
        }
    }

    @Test
    fun `missing required CoSec class fails fast with actionable IllegalStateException`() {
        val required = listOf(
            CoSecVersionGuard.SECURITY_CONTEXT_CLASS,
            CoSecVersionGuard.SERVER_WEB_EXCHANGE_CLASS,
            CoSecVersionGuard.REQUEST_SECURITY_CLASS,
            CoSecVersionGuard.REQUEST_SECURITY_COMPANION_CLASS,
            CoSecVersionGuard.AUTHENTICATED_PRINCIPAL_CLASS,
            CoSecVersionGuard.CREDENTIAL_CLASS,
            CoSecVersionGuard.CREDENTIAL_KIND_CLASS,
            CoSecVersionGuard.SERVER_WEB_EXCHANGES_CLASS,
        )
        val parent = CoSecCallerResolver::class.java.classLoader
        for (blocked in required) {
            val hidingLoader = object : ClassLoader(parent) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (name == blocked) throw ClassNotFoundException(name)
                    return super.loadClass(name, resolve)
                }
            }
            val error = assertThrows<IllegalStateException> {
                CoSecVersionGuard.verify(classLoader = hidingLoader, versionOf = { _, _ -> null })
            }
            error.message.assert().describedAs(blocked)
                .contains("wow-cosec requires CoSec >= 8.1.0")
                .contains(blocked)
            error.cause.assert().describedAs(blocked).isInstanceOf(ClassNotFoundException::class.java)

            val linkageLoader = object : ClassLoader(parent) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (name == blocked) throw NoClassDefFoundError(name)
                    return super.loadClass(name, resolve)
                }
            }
            val linkageError = assertThrows<IllegalStateException> {
                CoSecVersionGuard.verify(classLoader = linkageLoader, versionOf = { _, _ -> null })
            }
            linkageError.message.assert().describedAs(blocked)
                .contains("wow-cosec requires CoSec >= 8.1.0")
                .contains(blocked)
            linkageError.cause.assert().describedAs(blocked).isInstanceOf(NoClassDefFoundError::class.java)
        }
    }

    private fun assertIncompatible(label: String, broken: CoSecRuntimeClasses, expectedDetail: String) {
        val error = assertThrows<IllegalStateException> {
            CoSecVersionGuard.verifyClasses(broken, versionOf = { _, _ -> "8.1.2" })
        }
        error.message.assert().describedAs(label)
            .contains("wow-cosec requires CoSec >= 8.1.0")
            .contains("8.1.2")
            .contains(expectedDetail)
    }

    @Suppress("LongParameterList")
    private fun runtimeClasses(
        request: Class<*> = ValidRequestSecurity::class.java,
        companion: Class<*> = ValidRequestSecurity.Companion::class.java,
        principal: Class<*> = ValidPrincipal::class.java,
        credential: Class<*> = ValidCredential::class.java,
        kind: Class<*> = ValidCredentialKind::class.java,
        exchanges: Class<*> = ValidServerWebExchanges::class.java,
    ) = CoSecRuntimeClasses(
        securityContext = StubSecurityContext::class.java,
        serverWebExchange = StubServerWebExchange::class.java,
        requestSecurity = request,
        requestSecurityCompanion = companion,
        principal = principal,
        credential = credential,
        credentialKind = kind,
        serverWebExchanges = exchanges,
    )

    @Test
    fun `missing or incompatible RequestSecurity companion and of methods fail fast`() {
        val valid = runtimeClasses()
        CoSecVersionGuard.verifyClasses(valid)
        CoSecVersionGuard.verifyClasses(valid, versionOf = { _, _ -> "8.1.2" })

        assertIncompatible(
            "missing Companion field",
            runtimeClasses(request = MissingCompanionRequestSecurity::class.java),
            "missing required field",
        )
        assertIncompatible(
            "non-static Companion field",
            runtimeClasses(request = InstanceCompanionRequestSecurity::class.java),
            "incompatible field",
        )
        assertIncompatible(
            "wrong Companion field type",
            runtimeClasses(request = WrongCompanionTypeRequestSecurity::class.java),
            "incompatible field",
        )
        assertIncompatible(
            "missing Companion.of",
            runtimeClasses(
                request = RequestWithMissingOfCompanion::class.java,
                companion = RequestWithMissingOfCompanion.Companion::class.java,
            ),
            "missing required method",
        )
        assertIncompatible(
            "wrong Companion.of return",
            runtimeClasses(
                request = RequestWithWrongOfReturnCompanion::class.java,
                companion = RequestWithWrongOfReturnCompanion.Companion::class.java,
            ),
            "incompatible signature",
        )
        assertIncompatible(
            "missing getPrincipal",
            runtimeClasses(
                request = MissingPrincipalRequestSecurity::class.java,
                companion = MissingPrincipalRequestSecurity.Companion::class.java,
            ),
            "missing required method",
        )
        assertIncompatible(
            "wrong getPrincipal return",
            runtimeClasses(
                request = WrongPrincipalReturnRequestSecurity::class.java,
                companion = WrongPrincipalReturnRequestSecurity.Companion::class.java,
            ),
            "incompatible signature",
        )
    }

    @Test
    fun `missing or incompatible principal methods fail fast`() {
        assertIncompatible(
            "missing getCredential",
            runtimeClasses(
                request = RequestOfMissingCredentialPrincipal::class.java,
                companion = RequestOfMissingCredentialPrincipal.Companion::class.java,
                principal = MissingCredentialPrincipal::class.java,
            ),
            "missing required method",
        )
        assertIncompatible(
            "wrong getCredential return",
            runtimeClasses(
                request = RequestOfWrongCredentialPrincipal::class.java,
                companion = RequestOfWrongCredentialPrincipal.Companion::class.java,
                principal = WrongCredentialReturnPrincipal::class.java,
            ),
            "incompatible signature",
        )
        assertIncompatible(
            "static getCredential",
            runtimeClasses(
                request = RequestOfStaticCredentialPrincipal::class.java,
                companion = RequestOfStaticCredentialPrincipal.Companion::class.java,
                principal = StaticCredentialPrincipal::class.java,
            ),
            "incompatible signature",
        )
        assertIncompatible(
            "missing getApiKey",
            runtimeClasses(
                request = RequestOfMissingApiKeyPrincipal::class.java,
                companion = RequestOfMissingApiKeyPrincipal.Companion::class.java,
                principal = MissingApiKeyPrincipal::class.java,
            ),
            "missing required method",
        )
        assertIncompatible(
            "wrong getApiKey return",
            runtimeClasses(
                request = RequestOfWrongApiKeyPrincipal::class.java,
                companion = RequestOfWrongApiKeyPrincipal.Companion::class.java,
                principal = WrongApiKeyReturnPrincipal::class.java,
            ),
            "incompatible signature",
        )
    }

    @Test
    fun `missing or incompatible ServerWebExchanges methods fail fast`() {
        assertIncompatible(
            "missing securityContextOrNull",
            runtimeClasses(exchanges = MissingSecurityContextOrNullExchanges::class.java),
            "missing required method",
        )
        assertIncompatible(
            "non-static securityContextOrNull",
            runtimeClasses(exchanges = InstanceSecurityContextOrNullExchanges::class.java),
            "incompatible signature",
        )
        assertIncompatible(
            "wrong securityContextOrNull return",
            runtimeClasses(exchanges = WrongReturnSecurityContextOrNullExchanges::class.java),
            "incompatible signature",
        )
    }

    @Test
    fun `missing or incompatible CoSec credential getKind methods fail fast`() {
        assertIncompatible(
            "missing getKind",
            runtimeClasses(
                request = RequestOfMissingKind::class.java,
                companion = RequestOfMissingKind.Companion::class.java,
                principal = PrincipalOfMissingKind::class.java,
                credential = MissingKindCredential::class.java,
            ),
            "missing required method",
        )
        assertIncompatible(
            "wrong getKind return",
            runtimeClasses(
                request = RequestOfWrongKind::class.java,
                companion = RequestOfWrongKind.Companion::class.java,
                principal = PrincipalOfWrongKind::class.java,
                credential = WrongKindReturnCredential::class.java,
            ),
            "incompatible signature",
        )
    }

    @Test
    fun `missing or incompatible CoSec credential kind enum constants fail fast`() {
        assertIncompatible(
            "non-enum Credential.Kind",
            runtimeClasses(
                request = RequestOfNonEnumKind::class.java,
                companion = RequestOfNonEnumKind.Companion::class.java,
                principal = PrincipalOfNonEnumKind::class.java,
                credential = CredentialOfNonEnumKind::class.java,
                kind = NonEnumCredentialKind::class.java,
            ),
            "to be an enum declaring PERSON",
        )
        assertIncompatible(
            "missing PERSON constant",
            runtimeClasses(
                request = RequestOfMissingPerson::class.java,
                companion = RequestOfMissingPerson.Companion::class.java,
                principal = PrincipalOfMissingPerson::class.java,
                credential = CredentialOfMissingPerson::class.java,
                kind = MissingPersonCredentialKind::class.java,
            ),
            "missing required enum constant",
        )
        assertIncompatible(
            "missing WORKLOAD constant",
            runtimeClasses(
                request = RequestOfMissingWorkload::class.java,
                companion = RequestOfMissingWorkload.Companion::class.java,
                principal = PrincipalOfMissingWorkload::class.java,
                credential = CredentialOfMissingWorkload::class.java,
                kind = MissingWorkloadCredentialKind::class.java,
            ),
            "missing required enum constant",
        )
        assertIncompatible(
            "non-enum-constant PERSON field",
            runtimeClasses(
                request = RequestOfNonEnumConstantPerson::class.java,
                companion = RequestOfNonEnumConstantPerson.Companion::class.java,
                principal = PrincipalOfNonEnumConstantPerson::class.java,
                credential = CredentialOfNonEnumConstantPerson::class.java,
                kind = NonEnumConstantPersonKind::class.java,
            ),
            "to be an enum constant",
        )
    }

    private fun buildJar(path: Path, title: String, version: String, classNames: List<String>): Path {
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.IMPLEMENTATION_TITLE] = title
            mainAttributes[Attributes.Name.IMPLEMENTATION_VERSION] = version
        }
        val sourceLoader = CoSecCallerResolver::class.java.classLoader
        JarOutputStream(path.toFile().outputStream(), manifest).use { out ->
            classNames.forEach { className ->
                val entryName = className.replace('.', '/') + ".class"
                val bytes = checkNotNull(sourceLoader.getResourceAsStream(entryName)) {
                    "Missing class resource $entryName"
                }.use { it.readAllBytes() }
                out.putNextEntry(JarEntry(entryName))
                out.write(bytes)
                out.closeEntry()
            }
        }
        return path
    }

    private fun isolatedLoader(urls: Array<java.net.URL>, ownedNames: Collection<String>): URLClassLoader {
        val owned = ownedNames.toSet()
        val testLoader = CoSecCallerResolver::class.java.classLoader
        return object : URLClassLoader(urls, getPlatformClassLoader()) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name in owned) {
                    findLoadedClass(name) ?: findClass(name).also { if (resolve) resolveClass(it) }
                } else {
                    try {
                        super.loadClass(name, resolve)
                    } catch (_: ClassNotFoundException) {
                        testLoader.loadClass(name)
                    }
                }
        }
    }

    private companion object {
        val WOW_COSEC_GUARD_CLASSES: List<String> = run {
            val base = CoSecCallerResolver::class.java
            val pkg = base.packageName
            val prefixes = listOf(
                "CoSecCallerResolver",
                "CoSecCallerOptions",
                "CoSecVersionGuard",
                "CoSecRuntimeClasses",
            )
            val dir = Path.of(base.protectionDomain.codeSource.location.toURI()).resolve(pkg.replace('.', '/'))
            java.nio.file.Files.list(dir).use { stream ->
                stream
                    .map { it.fileName.toString() }
                    .filter { file ->
                        file.endsWith(".class") &&
                            prefixes.any { p -> file == "$p.class" || file.startsWith("$p$") }
                    }
                    .map { "$pkg.${it.removeSuffix(".class")}" }
                    .sorted()
                    .toList()
            }
        }
        val COSEC_PROBED_CLASSES = listOf(
            CoSecVersionGuard.REQUEST_SECURITY_CLASS,
            CoSecVersionGuard.REQUEST_SECURITY_COMPANION_CLASS,
            CoSecVersionGuard.AUTHENTICATED_PRINCIPAL_CLASS,
            CoSecVersionGuard.CREDENTIAL_CLASS,
            CoSecVersionGuard.CREDENTIAL_KIND_CLASS,
            CoSecVersionGuard.SERVER_WEB_EXCHANGES_CLASS,
        )
    }

    private class StubSecurityContext
    private class StubServerWebExchange

    @Suppress("unused")
    private enum class ValidCredentialKind { PERSON, WORKLOAD }

    @Suppress("unused")
    private enum class MissingPersonCredentialKind { WORKLOAD }

    @Suppress("unused")
    private enum class MissingWorkloadCredentialKind { PERSON }

    @Suppress("unused")
    private enum class NonEnumConstantPersonKind {
        WORKLOAD,
        ;

        companion object {
            const val PERSON: String = "person"
        }
    }

    @Suppress("unused")
    private class NonEnumCredentialKind

    @Suppress("unused")
    private class ValidCredential(val kind: ValidCredentialKind = ValidCredentialKind.PERSON)

    @Suppress("unused")
    private class MissingKindCredential

    @Suppress("unused")
    private class WrongKindReturnCredential(val kind: String = "PERSON")

    @Suppress("unused")
    private class CredentialOfNonEnumKind(val kind: NonEnumCredentialKind = NonEnumCredentialKind())

    @Suppress("unused")
    private class CredentialOfMissingPerson(
        val kind: MissingPersonCredentialKind = MissingPersonCredentialKind.WORKLOAD,
    )

    @Suppress("unused")
    private class CredentialOfMissingWorkload(
        val kind: MissingWorkloadCredentialKind = MissingWorkloadCredentialKind.PERSON,
    )

    @Suppress("unused")
    private class CredentialOfNonEnumConstantPerson(
        val kind: NonEnumConstantPersonKind = NonEnumConstantPersonKind.WORKLOAD,
    )

    @Suppress("unused")
    private class ValidPrincipal(val credential: ValidCredential? = null, val apiKey: Boolean = false)

    @Suppress("unused")
    private class MissingCredentialPrincipal(val apiKey: Boolean = false)

    @Suppress("unused")
    private class WrongCredentialReturnPrincipal(val credential: String? = null, val apiKey: Boolean = false)

    @Suppress("unused")
    private class StaticCredentialPrincipal(val apiKey: Boolean = false) {
        companion object {
            @JvmStatic
            val credential: ValidCredential? = null
        }
    }

    @Suppress("unused")
    private class MissingApiKeyPrincipal(val credential: ValidCredential? = null)

    @Suppress("unused")
    private class WrongApiKeyReturnPrincipal(val credential: ValidCredential? = null, val apiKey: String = "false")

    @Suppress("unused")
    private class PrincipalOfMissingKind(val credential: MissingKindCredential? = null, val apiKey: Boolean = false)

    @Suppress("unused")
    private class PrincipalOfWrongKind(val credential: WrongKindReturnCredential? = null, val apiKey: Boolean = false)

    @Suppress("unused")
    private class PrincipalOfNonEnumKind(val credential: CredentialOfNonEnumKind? = null, val apiKey: Boolean = false)

    @Suppress("unused")
    private class PrincipalOfMissingPerson(
        val credential: CredentialOfMissingPerson? = null,
        val apiKey: Boolean = false,
    )

    @Suppress("unused")
    private class PrincipalOfMissingWorkload(
        val credential: CredentialOfMissingWorkload? = null,
        val apiKey: Boolean = false,
    )

    @Suppress("unused")
    private class PrincipalOfNonEnumConstantPerson(
        val credential: CredentialOfNonEnumConstantPerson? = null,
        val apiKey: Boolean = false,
    )

    @Suppress("unused")
    private class ValidRequestSecurity(val principal: ValidPrincipal = ValidPrincipal()) {
        companion object {
            fun of(context: StubSecurityContext): ValidRequestSecurity = ValidRequestSecurity()
        }
    }

    @Suppress("unused")
    private class MissingCompanionRequestSecurity(val principal: ValidPrincipal = ValidPrincipal())

    @Suppress("unused", "VariableNaming")
    private class InstanceCompanionRequestSecurity(val principal: ValidPrincipal = ValidPrincipal()) {
        @JvmField
        val Companion: ValidRequestSecurity.Companion = ValidRequestSecurity.Companion
    }

    @Suppress("unused")
    private class WrongCompanionTypeRequestSecurity(val principal: ValidPrincipal = ValidPrincipal()) {
        companion object {
            const val Companion: String = "wrong"
        }
    }

    @Suppress("unused")
    private class RequestWithMissingOfCompanion(val principal: ValidPrincipal = ValidPrincipal()) {
        companion object
    }

    @Suppress("unused")
    private class RequestWithWrongOfReturnCompanion(val principal: ValidPrincipal = ValidPrincipal()) {
        companion object {
            fun of(context: StubSecurityContext): String = context.toString()
        }
    }

    @Suppress("unused")
    private class MissingPrincipalRequestSecurity(val marker: String = "missing") {
        companion object {
            fun of(context: StubSecurityContext): MissingPrincipalRequestSecurity = MissingPrincipalRequestSecurity()
        }
    }

    @Suppress("unused")
    private class WrongPrincipalReturnRequestSecurity(val principal: String = "alice") {
        companion object {
            fun of(context: StubSecurityContext): WrongPrincipalReturnRequestSecurity =
                WrongPrincipalReturnRequestSecurity()
        }
    }

    @Suppress("unused")
    private class RequestOfMissingCredentialPrincipal(
        val principal: MissingCredentialPrincipal = MissingCredentialPrincipal(),
    ) {
        companion object {
            fun of(context: StubSecurityContext): RequestOfMissingCredentialPrincipal =
                RequestOfMissingCredentialPrincipal()
        }
    }

    @Suppress("unused")
    private class RequestOfWrongCredentialPrincipal(
        val principal: WrongCredentialReturnPrincipal = WrongCredentialReturnPrincipal(),
    ) {
        companion object {
            fun of(context: StubSecurityContext): RequestOfWrongCredentialPrincipal =
                RequestOfWrongCredentialPrincipal()
        }
    }

    @Suppress("unused")
    private class RequestOfStaticCredentialPrincipal(
        val principal: StaticCredentialPrincipal = StaticCredentialPrincipal(),
    ) {
        companion object {
            fun of(context: StubSecurityContext): RequestOfStaticCredentialPrincipal =
                RequestOfStaticCredentialPrincipal()
        }
    }

    @Suppress("unused")
    private class RequestOfMissingApiKeyPrincipal(val principal: MissingApiKeyPrincipal = MissingApiKeyPrincipal()) {
        companion object {
            fun of(context: StubSecurityContext): RequestOfMissingApiKeyPrincipal = RequestOfMissingApiKeyPrincipal()
        }
    }

    @Suppress("unused")
    private class RequestOfWrongApiKeyPrincipal(
        val principal: WrongApiKeyReturnPrincipal = WrongApiKeyReturnPrincipal(),
    ) {
        companion object {
            fun of(context: StubSecurityContext): RequestOfWrongApiKeyPrincipal = RequestOfWrongApiKeyPrincipal()
        }
    }

    @Suppress("unused")
    private class RequestOfMissingKind(val principal: PrincipalOfMissingKind = PrincipalOfMissingKind()) {
        companion object {
            fun of(context: StubSecurityContext): RequestOfMissingKind = RequestOfMissingKind()
        }
    }

    @Suppress("unused")
    private class RequestOfWrongKind(val principal: PrincipalOfWrongKind = PrincipalOfWrongKind()) {
        companion object {
            fun of(context: StubSecurityContext): RequestOfWrongKind = RequestOfWrongKind()
        }
    }

    @Suppress("unused")
    private class RequestOfNonEnumKind(val principal: PrincipalOfNonEnumKind = PrincipalOfNonEnumKind()) {
        companion object {
            fun of(context: StubSecurityContext): RequestOfNonEnumKind = RequestOfNonEnumKind()
        }
    }

    @Suppress("unused")
    private class RequestOfMissingPerson(val principal: PrincipalOfMissingPerson = PrincipalOfMissingPerson()) {
        companion object {
            fun of(context: StubSecurityContext): RequestOfMissingPerson = RequestOfMissingPerson()
        }
    }

    @Suppress("unused")
    private class RequestOfMissingWorkload(val principal: PrincipalOfMissingWorkload = PrincipalOfMissingWorkload()) {
        companion object {
            fun of(context: StubSecurityContext): RequestOfMissingWorkload = RequestOfMissingWorkload()
        }
    }

    @Suppress("unused")
    private class RequestOfNonEnumConstantPerson(
        val principal: PrincipalOfNonEnumConstantPerson = PrincipalOfNonEnumConstantPerson(),
    ) {
        companion object {
            fun of(context: StubSecurityContext): RequestOfNonEnumConstantPerson = RequestOfNonEnumConstantPerson()
        }
    }

    @Suppress("unused")
    private object ValidServerWebExchanges {
        @JvmStatic
        fun securityContextOrNull(exchange: StubServerWebExchange): StubSecurityContext? =
            StubSecurityContext().takeIf { exchange.hashCode() >= 0 }
    }

    @Suppress("unused")
    private object MissingSecurityContextOrNullExchanges

    @Suppress("unused")
    private class InstanceSecurityContextOrNullExchanges {
        fun securityContextOrNull(exchange: StubServerWebExchange): StubSecurityContext? =
            StubSecurityContext().takeIf { exchange.hashCode() >= 0 }
    }

    @Suppress("unused")
    private object WrongReturnSecurityContextOrNullExchanges {
        @JvmStatic
        fun securityContextOrNull(exchange: StubServerWebExchange): String = exchange.toString()
    }
}
