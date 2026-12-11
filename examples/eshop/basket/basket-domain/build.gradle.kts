description = "Wow eShop: the basket context's aggregates"

// The domain module: the plugin runs KSP with wow-compiler over the aggregates (kernel models, their
// binding index, and the module's Manifest fragment), completes the fragment with the schemas of the types,
// offers the module's contract to its api module, and adds wow-kernel, which the generated code builds on.
plugins {
    id("me.ahoo.wow")
}

wow {
    contractPackage = "me.ahoo.wow.example.eshop.basket.api.basket"
    service = "eshop-basket-service"
}

dependencies {
    api(project(":eshop-basket-api"))
    // The ordering context's commands, which the checkout saga calls it with.
    implementation(project(":eshop-ordering-api"))
    testImplementation("me.ahoo.wow:wow-test")
}
