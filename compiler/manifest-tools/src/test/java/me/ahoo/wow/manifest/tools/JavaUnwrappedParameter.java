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
package me.ahoo.wow.manifest.tools;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonUnwrapped;

/** A Java class whose creator's parameter is marked and whose getter is not, for {@code UnwrappedPlacesTest}. */
public final class JavaUnwrappedParameter {
    private final String sku;
    private final UpHome home;

    @JsonCreator
    public JavaUnwrappedParameter(@JsonProperty("sku") String sku, @JsonUnwrapped UpHome home) {
        this.sku = sku;
        this.home = home;
    }

    public String getSku() {
        return sku;
    }

    public UpHome getHome() {
        return home;
    }
}
