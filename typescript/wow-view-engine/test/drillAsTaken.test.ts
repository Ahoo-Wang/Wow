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
  AggregationDateUnit,
  AggregationGroupType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import { drillGroups } from '../src/analysis/index.js';
import { drillConditions } from './fixtures/drill.js';
import { builtinFieldKindRegistry } from '../src/filter/index.js';
import type { AnalysisGroup, FieldDefinition } from '../src/model/index.js';
import { analysisConfig } from './fixtures.js';

const DAY = Date.UTC(2026, 8, 18);
const context = { timeZone: 'UTC' };

/**
 * A group is asked as its field takes it, or not at all: a view opened
 * under a condition the field refuses shows an issue and no records
 * (#10512).
 */
describe('drillConditions, where the field’s definition cuts its operators or its options', () => {
  const DAYS: AnalysisGroup = {
    alias: 'g',
    field: 'f',
    type: AggregationGroupType.DATE_HISTOGRAM,
    unit: AggregationDateUnit.DAY,
  };
  const VALUES: AnalysisGroup = {
    alias: 'g',
    field: 'f',
    type: AggregationGroupType.TERMS,
  };
  const BANDS: AnalysisGroup = {
    alias: 'g',
    field: 'f',
    type: AggregationGroupType.HISTOGRAM,
    interval: 10,
  };
  const asked = (
    field: Omit<FieldDefinition, 'name' | 'label'>,
    group: AnalysisGroup,
    key: unknown,
  ) =>
    drillConditions(
      analysisConfig({ groups: [group] }),
      [{ name: 'f', label: 'F', ...field }],
      builtinFieldKindRegistry,
      { g: key },
      context,
    );

  it.each<[string, Omit<FieldDefinition, 'name' | 'label'>, unknown]>([
    [
      'a text cut to IN',
      { kind: 'string', operators: [FilterOperator.IN] },
      'CN',
    ],
    [
      'a number cut to IN',
      { kind: 'number', operators: [FilterOperator.IN] },
      42,
    ],
  ])('asks %s by the IN of its one value', (_what, field, key) => {
    expect(asked(field, VALUES, key)).toEqual([
      { field: 'f', operator: FilterOperator.IN, value: [key] },
    ]);
  });

  it.each<
    [string, Omit<FieldDefinition, 'name' | 'label'>, AnalysisGroup, unknown]
  >([
    [
      'a date bucket over a field without BETWEEN',
      { kind: 'datetime', operators: [FilterOperator.LTE] },
      DAYS,
      DAY,
    ],
    [
      'a band over a field with one of its two bounds',
      { kind: 'number', operators: [FilterOperator.GTE] },
      BANDS,
      20,
    ],
    [
      'an option an enum does not list',
      { kind: 'enum', options: [{ value: 'NEW', label: 'New' }] },
      VALUES,
      'GONE',
    ],
    [
      'the empty string of a text without an operator for it',
      { kind: 'string', operators: [FilterOperator.EQ, FilterOperator.IN] },
      VALUES,
      '',
    ],
    [
      'the group without a value of a field without IS_NULL',
      { kind: 'string', operators: [FilterOperator.EQ] },
      VALUES,
      null,
    ],
  ])('says nothing of %s', (_what, field, group, key) => {
    expect(asked(field, group, key)).toBeNull();
  });

  it('still names a group whose condition the field does not take', () => {
    // A board's press reads a dimension's value from it.
    const drilled = drillGroups(
      analysisConfig({ groups: [DAYS] }),
      [
        {
          name: 'f',
          label: 'F',
          kind: 'datetime',
          operators: [FilterOperator.LTE],
        },
      ],
      builtinFieldKindRegistry,
      { g: DAY },
      context,
    );
    expect(drilled?.[0]?.conditions[0]?.operator).toBe(FilterOperator.BETWEEN);
  });

  it.each<[string, Omit<FieldDefinition, 'name' | 'label'>, unknown, unknown]>([
    [
      'by IN',
      { kind: 'string', operators: [FilterOperator.IN] },
      'A-1',
      { field: 'items.f', operator: FilterOperator.IN, value: ['A-1'] },
    ],
    [
      'not at all',
      { kind: 'enum', options: [{ value: 'NEW', label: 'New' }] },
      'GONE',
      null,
    ],
  ])('asks one element as its own field takes it: %s', (_how, f, key, asks) => {
    const conditions = drillConditions(
      analysisConfig({
        elements: [{ path: 'items' }],
        groups: [{ ...VALUES, field: 'items.f' }],
      }),
      [
        {
          name: 'items',
          label: 'Items',
          kind: 'elementMatch',
          elements: [{ name: 'f', label: 'F', ...f }],
        },
      ],
      builtinFieldKindRegistry,
      { g: key },
      context,
    );
    expect(conditions).toEqual(
      asks && [
        {
          field: 'items',
          operator: FilterOperator.ELEMENT_MATCH,
          value: { op: 'and', children: [asks] },
        },
      ],
    );
  });
});
