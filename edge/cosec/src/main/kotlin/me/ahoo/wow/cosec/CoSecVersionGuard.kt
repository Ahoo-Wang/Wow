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

import java.lang.reflect.Modifier
import java.net.URL

/**
 * Startup fail-fast guard verifying the CoSec runtime on the classpath satisfies `wow-cosec`'s minimum version
 * (`>= 8.1.0`) and required API surface (`ServerWebExchanges.securityContextOrNull`, `RequestSecurity.Companion.of`,
 * `RequestSecurity.principal`, `AuthenticatedPrincipal.credential`, `AuthenticatedPrincipal.apiKey`,
 * `Identity.Credential.kind`, and `Identity.Credential.Kind.{PERSON, WORKLOAD}`) before the first authenticated
 * request arrives (#11542).
 *
 * Classes are loaded by name with `initialize = false` so a missing or older CoSec jar fails fast with an actionable
 * [IllegalStateException] instead of crashing lazily on the first request with [NoSuchMethodError] or
 * [NoClassDefFoundError].
 *
 * A jar manifest's `Implementation-Version` is consulted only when the probed CoSec class comes from a separate code
 * source than `wow-cosec` and carries CoSec's module `Implementation-Title` (`runtime`, `spi`, `webflux`), so a
 * flattened application jar carrying the application's own version (e.g. `3.4.1`) is never mistaken for CoSec
 * (#10495); in flattened or shaded jars the API surface probes remain authoritative.
 */
internal object CoSecVersionGuard {
    internal const val MINIMUM_MAJOR = 8
    internal const val MINIMUM_MINOR = 1
    internal const val MINIMUM_VERSION = "8.1.0"

    internal const val SECURITY_CONTEXT_CLASS = "me.ahoo.cosec.api.context.SecurityContext"
    internal const val SERVER_WEB_EXCHANGE_CLASS = "org.springframework.web.server.ServerWebExchange"
    internal const val REQUEST_SECURITY_CLASS = "me.ahoo.cosec.runtime.http.RequestSecurity"
    internal const val REQUEST_SECURITY_COMPANION_CLASS = "me.ahoo.cosec.runtime.http.RequestSecurity\$Companion"
    internal const val AUTHENTICATED_PRINCIPAL_CLASS = "me.ahoo.cosec.spi.authn.AuthenticatedPrincipal"
    internal const val CREDENTIAL_CLASS = "me.ahoo.cosec.spi.identity.Identity\$Credential"
    internal const val CREDENTIAL_KIND_CLASS = "me.ahoo.cosec.spi.identity.Identity\$Credential\$Kind"
    internal const val SERVER_WEB_EXCHANGES_CLASS = "me.ahoo.cosec.webflux.ServerWebExchanges"

    private const val TITLE_RUNTIME = "runtime"
    private const val TITLE_SPI = "spi"
    private const val TITLE_WEBFLUX = "webflux"

    private val VERSION_PATTERN = Regex("""^(\d+)\.(\d+)(?:\.(\d+))?(?:([+-].*))?$""")

    @Volatile
    private var verified: Boolean = false

    /**
     * Verifies the classpath CoSec runtime once per JVM for `wow-cosec`'s class loader, caching only a successful
     * check.
     */
    fun verifyDefault() {
        if (verified) return
        verify(CoSecCallerResolver::class.java.classLoader)
        verified = true
    }

    /**
     * Loads and verifies the required CoSec classes from [classLoader] together with their CoSec jar manifest
     * `Implementation-Version`, throwing an actionable [IllegalStateException] if CoSec is older than
     * [MINIMUM_VERSION] or missing a required API member.
     */
    internal fun verify(
        classLoader: ClassLoader? = CoSecCallerResolver::class.java.classLoader,
        versionOf: (Class<*>, String) -> String? = ::coSecManifestVersionOf,
    ) {
        val classes = CoSecRuntimeClasses(
            securityContext = loadRequiredClass(SECURITY_CONTEXT_CLASS, classLoader),
            serverWebExchange = loadRequiredClass(SERVER_WEB_EXCHANGE_CLASS, classLoader),
            requestSecurity = loadRequiredClass(REQUEST_SECURITY_CLASS, classLoader),
            requestSecurityCompanion = loadRequiredClass(REQUEST_SECURITY_COMPANION_CLASS, classLoader),
            principal = loadRequiredClass(AUTHENTICATED_PRINCIPAL_CLASS, classLoader),
            credential = loadRequiredClass(CREDENTIAL_CLASS, classLoader),
            credentialKind = loadRequiredClass(CREDENTIAL_KIND_CLASS, classLoader),
            serverWebExchanges = loadRequiredClass(SERVER_WEB_EXCHANGES_CLASS, classLoader),
        )
        verifyClasses(classes, versionOf)
    }

    internal fun verifyClasses(
        classes: CoSecRuntimeClasses,
        versionOf: (Class<*>, String) -> String? = ::coSecManifestVersionOf,
    ) {
        val detectedVersion = verifyManifestVersions(classes, versionOf)
        requireStaticField(classes.requestSecurity, "Companion", classes.requestSecurityCompanion, detectedVersion)
        requireMethod(
            owner = classes.requestSecurityCompanion,
            methodName = "of",
            expectedReturnType = classes.requestSecurity,
            expectStatic = false,
            parameterTypes = arrayOf(classes.securityContext),
            detectedVersion = detectedVersion,
        )
        requireMethod(
            owner = classes.requestSecurity,
            methodName = "getPrincipal",
            expectedReturnType = classes.principal,
            expectStatic = false,
            detectedVersion = detectedVersion,
        )
        requireMethod(
            owner = classes.principal,
            methodName = "getCredential",
            expectedReturnType = classes.credential,
            expectStatic = false,
            detectedVersion = detectedVersion,
        )
        requireMethod(
            owner = classes.principal,
            methodName = "getApiKey",
            expectedReturnType = Boolean::class.javaPrimitiveType!!,
            expectStatic = false,
            detectedVersion = detectedVersion,
        )
        requireMethod(
            owner = classes.credential,
            methodName = "getKind",
            expectedReturnType = classes.credentialKind,
            expectStatic = false,
            detectedVersion = detectedVersion,
        )
        requireEnumConstant(classes.credentialKind, "PERSON", detectedVersion)
        requireEnumConstant(classes.credentialKind, "WORKLOAD", detectedVersion)
        requireMethod(
            owner = classes.serverWebExchanges,
            methodName = "securityContextOrNull",
            expectedReturnType = classes.securityContext,
            expectStatic = true,
            parameterTypes = arrayOf(classes.serverWebExchange),
            detectedVersion = detectedVersion,
        )
    }

    private fun verifyManifestVersions(
        classes: CoSecRuntimeClasses,
        versionOf: (Class<*>, String) -> String?,
    ): String? {
        val probed = listOf(
            classes.requestSecurity to TITLE_RUNTIME,
            classes.principal to TITLE_SPI,
            classes.credential to TITLE_SPI,
            classes.credentialKind to TITLE_SPI,
            classes.serverWebExchanges to TITLE_WEBFLUX,
        )
        var detectedVersion: String? = null
        for ((type, expectedTitle) in probed) {
            val detected = versionOf(type, expectedTitle)?.trim()?.ifEmpty { null } ?: continue
            if (detectedVersion == null) detectedVersion = detected
            if (!isSupportedVersion(detected)) {
                throw IllegalStateException(
                    "wow-cosec requires CoSec >= $MINIMUM_VERSION, but found CoSec $detected " +
                        "(from ${type.name}). Upgrade your CoSec dependencies to $MINIMUM_VERSION or newer.",
                )
            }
        }
        return detectedVersion
    }

    /**
     * Returns whether a manifest version string satisfies `>= 8.1.0`. Unparseable strings are not rejected here and
     * fall back to the API surface probes.
     */
    internal fun isSupportedVersion(version: String): Boolean {
        val match = VERSION_PATTERN.matchEntire(version.trim()) ?: return true
        val major = match.groupValues[1].toIntOrNull() ?: return true
        val minor = match.groupValues[2].toIntOrNull() ?: return true
        val patch = match.groupValues[3].ifEmpty { "0" }.toIntOrNull() ?: return true
        val suffix = match.groupValues[4].ifEmpty { null }
        return when {
            major != MINIMUM_MAJOR -> major > MINIMUM_MAJOR
            minor != MINIMUM_MINOR -> minor > MINIMUM_MINOR
            patch > 0 -> true
            else -> suffix == null || suffix.startsWith("+")
        }
    }

    internal fun coSecManifestVersionOf(
        type: Class<*>,
        expectedTitle: String,
        callerLocation: URL? = CoSecCallerResolver::class.java.protectionDomain?.codeSource?.location,
    ): String? {
        val typeLocation = type.protectionDomain?.codeSource?.location ?: return null
        if (callerLocation != null && typeLocation == callerLocation) {
            return null
        }
        val pkg = type.`package` ?: return null
        if (pkg.implementationTitle != expectedTitle) {
            return null
        }
        return pkg.implementationVersion?.trim()?.ifEmpty { null }
    }

    private fun loadRequiredClass(name: String, classLoader: ClassLoader?): Class<*> =
        probe("missing or unloadable required class $name", detectedVersion = null) {
            Class.forName(name, false, classLoader)
        }

    private fun requireStaticField(
        owner: Class<*>,
        fieldName: String,
        expectedType: Class<*>,
        detectedVersion: String?,
    ) {
        val field = probe("missing required field ${owner.name}.$fieldName", detectedVersion) {
            owner.getField(fieldName)
        }
        if (!Modifier.isStatic(field.modifiers) || field.type != expectedType) {
            failIncompatible(
                "incompatible field ${owner.name}.$fieldName: expected static field of type " +
                    "${expectedType.name}, found ${field.type.name}",
                detectedVersion = detectedVersion,
            )
        }
    }

    @Suppress("LongParameterList")
    private fun requireMethod(
        owner: Class<*>,
        methodName: String,
        expectedReturnType: Class<*>,
        expectStatic: Boolean,
        parameterTypes: Array<Class<*>> = emptyArray(),
        detectedVersion: String?,
    ) {
        val params = parameterTypes.joinToString(", ") { it.name }
        val method = probe("missing required method ${owner.name}.$methodName($params)", detectedVersion) {
            owner.getMethod(methodName, *parameterTypes)
        }
        if (Modifier.isStatic(method.modifiers) != expectStatic || method.returnType != expectedReturnType) {
            val kind = if (expectStatic) "static" else "instance"
            failIncompatible(
                "incompatible signature for ${owner.name}.$methodName($params): expected $kind method returning " +
                    "${expectedReturnType.name}, found ${method.returnType.name}",
                detectedVersion = detectedVersion,
            )
        }
    }

    private fun requireEnumConstant(enumClass: Class<*>, constantName: String, detectedVersion: String?) {
        if (!enumClass.isEnum) {
            failIncompatible(
                "expected ${enumClass.name} to be an enum declaring $constantName",
                detectedVersion = detectedVersion,
            )
        }
        val field = probe("missing required enum constant ${enumClass.name}.$constantName", detectedVersion) {
            enumClass.getField(constantName)
        }
        if (!field.isEnumConstant) {
            failIncompatible(
                "expected ${enumClass.name}.$constantName to be an enum constant",
                detectedVersion = detectedVersion,
            )
        }
    }

    private fun <T> probe(detail: String, detectedVersion: String?, lookup: () -> T): T = try {
        lookup()
    } catch (missing: ReflectiveOperationException) {
        failIncompatible(detail, detectedVersion = detectedVersion, cause = missing)
    } catch (linkage: LinkageError) {
        failIncompatible(detail, detectedVersion = detectedVersion, cause = linkage)
    }

    private fun failIncompatible(
        detail: String,
        detectedVersion: String?,
        cause: Throwable? = null,
    ): Nothing {
        val detected = detectedVersion?.let { " (detected CoSec $it)" }.orEmpty()
        throw IllegalStateException(
            "wow-cosec requires CoSec >= $MINIMUM_VERSION$detected: $detail. " +
                "Upgrade your CoSec dependencies to $MINIMUM_VERSION or newer.",
            cause,
        )
    }
}

internal data class CoSecRuntimeClasses(
    val securityContext: Class<*>,
    val serverWebExchange: Class<*>,
    val requestSecurity: Class<*>,
    val requestSecurityCompanion: Class<*>,
    val principal: Class<*>,
    val credential: Class<*>,
    val credentialKind: Class<*>,
    val serverWebExchanges: Class<*>,
)
