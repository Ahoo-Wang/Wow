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

import java.util.List;
import java.util.Map;

/** A state whose any-getter is a field's getter, its map's values lists of a class with a sensitive property. */
public class JavaCardExtrasByGetter {
    private String sku;
    // Final: a field its any-getter writes as entries that nothing reads back is refused when assignable (#9181).
    private final Map<String, List<JavaSecretCard>> extras = Map.of();

    public String getSku() {
        return sku;
    }

    public void setSku(String sku) {
        this.sku = sku;
    }

    @JsonAnyGetter
    public Map<String, List<JavaSecretCard>> getExtras() {
        return extras;
    }
}
