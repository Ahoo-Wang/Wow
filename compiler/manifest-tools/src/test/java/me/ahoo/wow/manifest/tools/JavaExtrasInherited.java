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

import java.util.Map;

/**
 * A state whose any-getter overrides the getter of a field its superclass declares: Jackson writes the entries beside
 * the properties, and no {@code extras} key, though the superclass alone writes one.
 */
public class JavaExtrasInherited extends JavaExtrasBase {
    @JsonAnyGetter
    @Override
    public Map<String, Object> getExtras() {
        return super.getExtras();
    }

    @JsonAnySetter
    public void putExtra(String key, Object value) {
    }
}
