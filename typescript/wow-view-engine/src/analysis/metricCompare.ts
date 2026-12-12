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

import type { AnalysisViewConfig, RecordData } from '../model/index.js';
import { amountCurrency } from './currency.js';

/** Whether metrics `a` and `b` on `row` are amounts in different currencies. */
export function apartIn(
  config: Pick<AnalysisViewConfig, 'metrics'>,
  row: RecordData,
  a: string,
  b: string,
): boolean {
  const one = amountCurrency(a, config, row);
  const other = amountCurrency(b, config, row);
  return one !== undefined && other !== undefined && one !== other;
}

/** The headline's difference from what it is compared with, by `mode`. */
export function deltaOf(
  value: number | null,
  compare: number | null,
  mode: 'delta' | 'percent',
): number | null {
  if (value === null || compare === null) return null;
  if (mode === 'delta') return value - compare;
  // By the comparison's size, as a period change is (`changeOf`): a loss of
  // 50 against a planned loss of 100 beat the plan by half of it, +50%.
  return compare === 0 ? null : (value - compare) / Math.abs(compare);
}
