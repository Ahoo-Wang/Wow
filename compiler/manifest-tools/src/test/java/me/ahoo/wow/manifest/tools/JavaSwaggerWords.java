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
import me.ahoo.wow.api.annotation.Summary;

/** A Java class documented with swagger's {@code @Schema}: on a field, on a getter, and Wow's own beside it. */
@Schema(title = "Java words", description = "A Java class with swagger's words.")
public class JavaSwaggerWords {
    @Schema(title = "Field", description = "On the Java field.")
    public String onField;

    private String onGetter;

    @Summary("Wow's")
    @Schema(title = "Swagger's", description = "Only the description is swagger's.")
    public String both;

    @Schema(title = "Getter", description = "On the Java getter.")
    public String getOnGetter() {
        return onGetter;
    }

    public void setOnGetter(String onGetter) {
        this.onGetter = onGetter;
    }

    /** A record: the component's annotation is its field's, its accessor's and its parameter's. */
    public record Component(@Schema(title = "Component", description = "On the record component.") String value) {
    }
}
