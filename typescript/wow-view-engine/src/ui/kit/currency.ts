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

import type { RecordData } from '../../model/index.js';
import { inCurrency, isCurrencyCode } from '../../model/currency.js';
import { recordValue } from '../../record/index.js';
import { type DisplayField } from '../../runtime/reading/display.js';

/**
 * A field as it reads on this row: money whose currency each record holds
 * (`currencyPath`) written in the currency the row holds, where it holds
 * one the engine can write — else as the field reads, in its digits and no
 * currency, which is never a currency it guessed.
 */
export function inRowCurrency<F extends DisplayField>(
  field: F,
  row: RecordData | undefined,
): F {
  if (field.currencyPath === undefined || !row) return field;
  const code = recordValue(row, field.currencyPath);
  return isCurrencyCode(code)
    ? { ...field, numberFormat: inCurrency(field.numberFormat, code) }
    : field;
}
