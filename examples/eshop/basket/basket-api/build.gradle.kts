description = "Wow eShop: the basket context's commands, events and value types"

plugins {
    id("me.ahoo.wow.api")
}

dependencies {
    // The domain module whose contract this api module carries.
    wowContract(project(":eshop-basket-domain"))
    // The commands' Jakarta constraints, which the host checks at admission.
    api("jakarta.validation:jakarta.validation-api")
    // The query fields of the generated contract code (EshopBasketContract.<Aggregate>.STATE__*).
    api("me.ahoo.wow:wow-query-api")
}
