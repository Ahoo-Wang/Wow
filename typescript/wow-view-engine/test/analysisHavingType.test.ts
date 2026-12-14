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
 * An analysis's stored having mirrors the client's `HavingExpression` with
 * literal enum strings (#9137, #9037): every operand (`value`, `lower`,
 * `upper`, each of `values`) may be a `number` or a number's exact text
 * (`'9007199254740993'`), so an analysis can filter groups past 2^53.
 */

import { describe, expectTypeOf, it } from 'vitest';
import type { AnalysisHavingExpression, HavingRow } from '../src/index.js';

type HavingOperand = number | string;

/** `AnalysisHavingExpression` with literal enums and exact-text operands. */
type ExpectedHaving =
  | {
      type: 'condition';
      metric: string;
      operator: 'eq' | 'ne' | 'gt' | 'gte' | 'lt' | 'lte';
      value: HavingOperand;
    }
  | {
      type: 'between';
      metric: string;
      lower: HavingOperand;
      upper: HavingOperand;
    }
  | {
      type: 'in';
      metric: string;
      values: [HavingOperand, ...HavingOperand[]];
    }
  | { type: 'is-null'; metric: string; negated?: boolean }
  | { type: 'and' | 'or'; operands: [ExpectedHaving, ...ExpectedHaving[]] };

describe("an analysis's having", () => {
  it('accepts numeric and exact-text operands across every having node', () => {
    expectTypeOf<AnalysisHavingExpression>().toExtend<ExpectedHaving>();
    expectTypeOf<ExpectedHaving>().toExtend<AnalysisHavingExpression>();
    expectTypeOf<{
      type: 'condition';
      metric: 'maxId';
      operator: 'gte';
      value: '9007199254740993';
    }>().toExtend<AnalysisHavingExpression>();
    expectTypeOf<{
      type: 'between';
      metric: 'maxId';
      lower: 9007199254740992;
      upper: '9007199254740993';
    }>().toExtend<AnalysisHavingExpression>();
    expectTypeOf<{
      type: 'in';
      metric: 'maxId';
      values: [1, '9007199254740993'];
    }>().toExtend<AnalysisHavingExpression>();
    expectTypeOf<HavingRow['value']>().toEqualTypeOf<number | string | null>();
  });
});
