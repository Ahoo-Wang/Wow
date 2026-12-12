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

/**
 * An analysis's having stays numeric (#9037): the client's `HavingExpression`
 * takes a number's exact text as an operand, but a view's config stores an
 * analysis, and its structure keeps numbers. `AnalysisHavingExpression` is
 * the same set of values as before the client widened, held here both ways.
 */

import { describe, expectTypeOf, it } from 'vitest';
import type { AnalysisHavingExpression } from '../src/index.js';

/** `AnalysisHavingExpression` as it was, every operand a number, written out. */
type NumericHaving =
  | {
      type: 'condition';
      metric: string;
      operator: 'eq' | 'ne' | 'gt' | 'gte' | 'lt' | 'lte';
      value: number;
    }
  | { type: 'between'; metric: string; lower: number; upper: number }
  | { type: 'in'; metric: string; values: [number, ...number[]] }
  | { type: 'is-null'; metric: string; negated?: boolean }
  | { type: 'and' | 'or'; operands: [NumericHaving, ...NumericHaving[]] };

describe("an analysis's having", () => {
  it('holds the values it held before, and no text operand', () => {
    expectTypeOf<AnalysisHavingExpression>().toExtend<NumericHaving>();
    expectTypeOf<NumericHaving>().toExtend<AnalysisHavingExpression>();
    expectTypeOf<{
      type: 'condition';
      metric: 'm';
      operator: 'gte';
      value: '9007199254740993';
    }>().not.toExtend<AnalysisHavingExpression>();
    expectTypeOf<{
      type: 'in';
      metric: 'm';
      values: ['9007199254740993'];
    }>().not.toExtend<AnalysisHavingExpression>();
  });
});
