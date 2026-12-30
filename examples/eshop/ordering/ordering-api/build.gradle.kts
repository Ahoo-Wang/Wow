import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

description = "Wow eShop: the ordering context's commands, events and value types"

plugins {
    id("me.ahoo.wow.api")
}

dependencies {
    // The domain module whose contract this api module carries.
    wowContract(project(":eshop-ordering-domain"))
    // The commands' Jakarta constraints, which the host checks at admission.
    api("jakarta.validation:jakarta.validation-api")
    // The query fields of the generated contract code (EshopOrderingContract.<Aggregate>.STATE__*).
    api("me.ahoo.wow:wow-query-api")
}

// `List<@Valid OrderItem>`: without it, Kotlin leaves the annotation of a type argument out of the class file, and no
// item of an order would be checked.
tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        freeCompilerArgs.add("-Xemit-jvm-type-annotations")
    }
}
