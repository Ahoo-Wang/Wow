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

import {
  isExactNumberText,
  type CurrencyReading,
  type FieldNumeric,
  type Issue,
  type NumberFormat,
} from '../../model/index.js';
import { inCurrency } from '../../model/currency.js';
import { formatNumber } from './numbers.js';

/** The one word these readings take from the surface's catalogue. */
interface CurrencyWords {
  label(key: 'label.value.mixed-currencies', params?: Issue['params']): string;
}

/**
 * An aggregate of money as its currency lets it read: in the one currency
 * its records are in, or — records in several — 「多种货币」, since a sum of
 * yuan and yen is no amount (the kernel has already taken the number
 * away). `undefined` where nothing is known, and the caller reads the
 * value as it would.
 */
export function currencyText(
  value: unknown,
  reading: CurrencyReading | undefined,
  format: NumberFormat | undefined,
  messages: CurrencyWords,
  locale: string | undefined,
): string | undefined {
  if (reading?.type === 'mixed')
    return messages.label('label.value.mixed-currencies', {
      count: reading.count,
    });
  if (
    reading?.type === 'one' &&
    (typeof value === 'number' || isExactNumberText(value))
  )
    return formatNumber(value, inCurrency(format, reading.code), locale);
  return undefined;
}

/**
 * The currency column a file writes beside money (`csvCellText`): the
 * field's fixed currency, or the one this row's `reading` says — the
 * record's own, or an aggregate's, which reads 「多种货币」 where its
 * records are in several. Empty where none is known.
 */
export function currencyCsvText(
  numeric: FieldNumeric | undefined,
  reading: CurrencyReading | undefined,
  messages: CurrencyWords,
): string {
  if (numeric?.type === 'money' && numeric.currency !== undefined)
    return numeric.currency.toUpperCase();
  if (reading?.type === 'mixed')
    return messages.label('label.value.mixed-currencies');
  return reading?.type === 'one' ? reading.code : '';
}
