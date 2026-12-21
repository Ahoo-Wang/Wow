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
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Java event fixtures for replay retention checks (#10175). */
public final class JavaEventRetentionFixtures {
    private JavaEventRetentionFixtures() {
    }

    /** A non-final ignored Java field beside a paired any-setter, lost on replay. */
    public static class JavaOpenIgnoredField extends UsOpen {
        private String sku = "";
        @JsonIgnore
        public String note = "";

        public JavaOpenIgnoredField() {
        }

        public JavaOpenIgnoredField(String sku) {
            this.sku = sku;
        }

        public String getSku() {
            return sku;
        }

        public void setSku(String sku) {
            this.sku = sku;
        }
    }

    /** A read-only final Java field beside a paired any-setter whose creator reads it back under another name. */
    public static class JavaRestoredOpenTotal extends UsOpen {
        private final String sku;
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        private final Long total;

        public JavaRestoredOpenTotal(String sku, Long total) {
            this.sku = sku;
            this.total = total;
        }

        @JsonCreator
        public static JavaRestoredOpenTotal of(
            @JsonProperty("sku") String sku,
            @JsonProperty("sum") Long sum
        ) {
            return new JavaRestoredOpenTotal(sku, sum);
        }

        public String getSku() {
            return sku;
        }

        public Long getTotal() {
            return total;
        }

        public Long getSum() {
            return total;
        }
    }

    /** A final Java field omitted when null while its creator fills a non-null default. */
    public static class JavaDefaultedNote {
        private final String sku;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private final String note;

        public JavaDefaultedNote(String sku, String note) {
            this.sku = sku;
            this.note = note;
        }

        @JsonCreator
        public static JavaDefaultedNote of(
            @JsonProperty("sku") String sku,
            @JsonProperty("note") String note
        ) {
            return new JavaDefaultedNote(sku, note == null ? "WELCOME" : note);
        }

        public String getSku() {
            return sku;
        }

        public String getNote() {
            return note;
        }
    }
}
