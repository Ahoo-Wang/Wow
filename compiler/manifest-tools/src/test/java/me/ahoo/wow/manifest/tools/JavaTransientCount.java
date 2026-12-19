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

import java.util.Objects;

/**
 * A count a getter writes under its name, held in a transient field nothing reads back, in a state the snapshot probe
 * cannot build: its one constructor requires a code.
 */
public class JavaTransientCount {
    private final UpCode code;
    private transient int count;

    @JsonCreator
    public JavaTransientCount(@JsonProperty("code") UpCode code) {
        this.code = Objects.requireNonNull(code, "code");
    }

    public UpCode getCode() {
        return code;
    }

    public int getCount() {
        return count;
    }

    public void inc() {
        count++;
    }
}
