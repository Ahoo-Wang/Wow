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

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A state whose any-getter and any-setter are a field with a getter of its own: Jackson writes the entries beside the
 * properties, flat, and no {@code extras} key.
 */
public class JavaExtrasByField {
    @JsonAnyGetter
    @JsonAnySetter
    private final Map<String, Object> extras = new LinkedHashMap<>();
    private String sku;

    public JavaExtrasByField() {
        extras.put("card", "c-1");
    }

    public String getSku() {
        return sku;
    }

    public void setSku(String sku) {
        this.sku = sku;
    }

    /** The field's getter, by its bean name: Jackson takes the field's property as the any-getter and writes no key of it. */
    public Map<String, Object> getExtras() {
        return extras;
    }
}
