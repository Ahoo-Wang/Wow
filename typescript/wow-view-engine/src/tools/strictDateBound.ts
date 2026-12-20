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

import { FilterOperators } from '../model/index.js';
import { isRecordObject } from './text.js';

const DAY_ONLY = /^(\d{4})-(\d{2})-(\d{2})$/;

/**
 * The value a strict date bound (`gt`, `lt`) keeps its meaning by as an
 * inclusive one: a day moves to the next (`gt`) or the previous (`lt`)
 * day; an instant, or a relative or absolute value, on a field compared
 * by instant is kept (inclusive differs at that one instant alone); any
 * other value on a field of whole days, whose day may depend on a time
 * zone, and a preset, which has no adjacent bound, are refused
 * (`undefined`). An inclusive bound is kept as given.
 */
export function strictDateBound(
  op: string,
  value: unknown,
  dayGrain = false,
): unknown {
  if (op !== FilterOperators.GT && op !== FilterOperators.LT) return value;
  const day = typeof value === 'string' ? DAY_ONLY.exec(value.trim()) : null;
  if (!day) {
    if (dayGrain) return undefined;
    if (
      isRecordObject(value) &&
      (value.type === 'relative' || value.type === 'absolute')
    )
      return value;
    const at =
      typeof value === 'number' && Number.isFinite(value)
        ? value
        : typeof value === 'string'
          ? Date.parse(value)
          : Number.NaN;
    return Number.isNaN(at) ? undefined : value;
  }
  const date = new Date(
    Date.UTC(Number(day[1]), Number(day[2]) - 1, Number(day[3])),
  );
  date.setUTCDate(date.getUTCDate() + (op === FilterOperators.GT ? 1 : -1));
  return date.toISOString().slice(0, 10);
}
