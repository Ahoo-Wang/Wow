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

import { readInstant } from '@ahoo-wang/wow-view-engine/spi';
import { isValidEpochText } from './normalizeDateValue.js';
import { FilterOperators } from './wire.js';
import { isRecordObject } from './text.js';

const DAY_MS = 86_400_000;
const EPOCH_DIGITS = /^-?\d+$/;

/**
 * The value a strict date bound (`gt`, `lt`) keeps its meaning by as an
 * inclusive one: a day, plain or as an absolute value, moves to the next
 * (`gt`) or the previous (`lt`) day, in the zone the value names; an
 * instant, or a relative or absolute value, on a field compared by instant
 * is kept (inclusive differs at that one instant alone); any other value on
 * a field of whole days, whose day may depend on a time zone, and a preset,
 * which has no adjacent bound, are refused (`undefined`). An inclusive
 * bound is kept as given.
 */
export function strictDateBound(
  op: string,
  value: unknown,
  dayGrain = false,
  unit?: 'seconds' | 'milliseconds',
): unknown {
  if (op !== FilterOperators.GT && op !== FilterOperators.LT) return value;
  const absolute =
    isRecordObject(value) && value.type === 'absolute' ? value : undefined;
  const from = absolute ? absolute.from : value;
  const day = typeof from === 'string' ? readInstant(from) : undefined;
  if (day?.dayOnly) {
    const moved = day.ms + (op === FilterOperators.GT ? DAY_MS : -DAY_MS);
    const [beside] = new Date(moved).toISOString().split('T');
    // Its `to`, if any, is that same day (`secondEndRefusal`).
    return absolute
      ? {
          type: absolute.type,
          from: beside,
          ...(absolute.timeZone === undefined
            ? {}
            : { timeZone: absolute.timeZone }),
        }
      : beside;
  }
  if (dayGrain) return undefined;
  if (absolute || (isRecordObject(value) && value.type === 'relative'))
    return value;
  if (typeof value === 'number' && Number.isFinite(value)) return value;
  if (typeof value === 'string') {
    const trimmed = value.trim();
    if (EPOCH_DIGITS.test(trimmed)) {
      return isValidEpochText(trimmed, unit) &&
        readInstant(trimmed, unit) !== undefined
        ? value
        : undefined;
    }
    return Number.isNaN(Date.parse(value)) ? undefined : value;
  }
  return undefined;
}
