description = "Wow eShop: the inventory context's aggregates"

// The domain module: the plugin runs KSP with wow-compiler over the aggregates (kernel models, their
// binding index, and the module's Manifest fragment), completes the fragment with the schemas of the types,
// offers the module's contract to its api module, and adds wow-kernel, which the generated code builds on.
plugins {
    id("me.ahoo.wow")
}

wow {
    contractPackage = "me.ahoo.wow.example.eshop.inventory.api.stock"
    service = "eshop-inventory-service"
}

dependencies {
    api(project(":eshop-inventory-api"))
    testImplementation("me.ahoo.wow:wow-test")
}
