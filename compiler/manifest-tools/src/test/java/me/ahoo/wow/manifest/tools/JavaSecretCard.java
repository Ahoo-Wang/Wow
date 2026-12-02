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

import me.ahoo.wow.api.query.annotation.Sensitive;
import me.ahoo.wow.api.query.annotation.SensitivityLevel;

/** A class that holds a sensitive property. */
public class JavaSecretCard {
    @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
    private String number;

    /** A card of the given number. */
    public static JavaSecretCard of(String number) {
        JavaSecretCard card = new JavaSecretCard();
        card.setNumber(number);
        return card;
    }

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }
}
