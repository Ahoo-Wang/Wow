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

package me.ahoo.wow.spi.json;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.util.Objects;

/** A Java type whose type id is a field of each subtype, marked read-only. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
@JsonSubTypes(@JsonSubTypes.Type(value = JavaToken.Badge.class, name = "badge"))
public abstract class JavaToken {
    /** A token whose type id its read-only field holds. */
    public static final class Badge extends JavaToken {
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        private final String kind = "badge";

        private String label;

        public String getLabel() {
            return label;
        }

        public void setLabel(String label) {
            this.label = label;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Badge that && Objects.equals(kind, that.kind) && Objects.equals(label, that.label);
        }

        @Override
        public int hashCode() {
            return Objects.hash(kind, label);
        }
    }
}
