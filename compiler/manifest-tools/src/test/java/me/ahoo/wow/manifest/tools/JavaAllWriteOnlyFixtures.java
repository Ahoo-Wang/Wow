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

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonBackReference;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.HashMap;
import java.util.Map;

/**
 * Plain Java classes (no class-level annotations, so Jackson serializes them via {@code UnknownSerializer} as
 * {@code {}}) whose every property is write-only or setter-only (#9180).
 */
public final class JavaAllWriteOnlyFixtures {
    private JavaAllWriteOnlyFixtures() {
    }

    public static class WriteOnlyField {
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        public String pin = "default";
    }

    public static class SetterOnly {
        private String secret = "default";

        public void setPin(String value) {
            this.secret = value;
        }

        public String pinOf() {
            return secret;
        }
    }

    public static class AnySetterOnly {
        private final Map<String, Object> entries = new HashMap<>();

        @JsonAnySetter
        public void put(String key, Object value) {
            entries.put(key, value);
        }

        public Map<String, Object> entriesOf() {
            return entries;
        }
    }

    public static class CreatorOnly {
        private final String pin;

        @JsonCreator
        public CreatorOnly(@JsonProperty(value = "pin", access = JsonProperty.Access.WRITE_ONLY) String pin) {
            this.pin = pin;
        }

        public String pinOf() {
            return pin;
        }
    }

    public static class BackReferenceOnly {
        @JsonBackReference
        private Object parent;

        public void setParent(Object parent) {
            this.parent = parent;
        }

        public Object parentOf() {
            return parent;
        }
    }

    public static class DelegatingOnly {
        private final String raw;

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public DelegatingOnly(String raw) {
            this.raw = raw;
        }

        public String rawOf() {
            return raw;
        }
    }

    public static class UninstantiableOnly {
        private final String pin;

        public UninstantiableOnly(String pin) {
            this.pin = pin;
        }

        public String pinOf() {
            return pin;
        }
    }
}
