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

import io.swagger.v3.oas.annotations.media.Schema;
import me.ahoo.wow.api.annotation.Description;
import me.ahoo.wow.api.annotation.Summary;

/** Java interfaces and classes carrying property words for inheritance tests (#8677). */
public final class JavaWordedContracts {
    private JavaWordedContracts() {
    }

    public interface BaseCoded {
        @Schema(title = "Base code", description = "Declared on Java superinterface.")
        String getCode();

        @Schema(title = "Active", description = "Declared on Java boolean getter.")
        boolean isActive();
    }

    public interface DirectCoded extends BaseCoded {
        @Summary("Static constant ignored")
        String code = "STATIC_CONSTANT_IGNORED";

        @Override
        @Schema(title = "Direct code")
        String getCode();
    }

    public static class JavaImplementingDirectCoded implements DirectCoded {
        private final String code;
        private final boolean active;

        public JavaImplementingDirectCoded(String code, boolean active) {
            this.code = code;
            this.active = active;
        }

        @Override
        public String getCode() {
            return code;
        }

        @Override
        public boolean isActive() {
            return active;
        }
    }

    public static class BaseItem {
        @Summary("Base secret")
        private String hidden;

        @Summary("Base label")
        @Description("Declared on Java superclass field.")
        protected String label;

        public BaseItem(String label, String hidden) {
            this.label = label;
            this.hidden = hidden;
        }

        public String getLabel() {
            return label;
        }

        public String getHiddenValue() {
            return hidden;
        }
    }

    public static class SubItem extends BaseItem {
        public SubItem(String label, String hidden) {
            super(label, hidden);
        }

        @Override
        @Schema(title = "Sub getter label")
        public String getLabel() {
            return super.getLabel();
        }
    }

    public static class RedeclaredFieldSubItem extends BaseItem {
        private final String label;

        public RedeclaredFieldSubItem(String label, String hidden) {
            super(label, hidden);
            this.label = label;
        }

        @Override
        public String getLabel() {
            return label;
        }
    }

    public static class JavaImplementingKotlin implements SchemaWordsInheritanceTest.KotlinContract {
        private final String title;
        private final boolean active;

        public JavaImplementingKotlin(String title, boolean active) {
            this.title = title;
            this.active = active;
        }

        @Override
        public String getTitle() {
            return title;
        }

        @Override
        public boolean isActive() {
            return active;
        }
    }

    public interface Weighted {
        @Schema(title = "Weight", description = "Weight in grams.")
        int weight();
    }

    public record WeightedRecord(int weight) implements Weighted {
    }
}
