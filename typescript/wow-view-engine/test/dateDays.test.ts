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
import { drillConditions } from '../src/analysis/index.js';
import {
  builtinFieldKindRegistry,
  compileFilter,
} from '../src/filter/index.js';
import type {
  FieldDefinition,
  FieldTemporal,
  FilterNode,
  FilterOperatorName,
} from '../src/model/index.js';
import { analysisConfig } from './fixtures.js';

/**
 * A field of days the store keeps as dates (`kind: 'date'`,
 * `temporal: { type: 'date' }`) is filtered by days, whatever the viewer's
 * zone (#7320). The server reads a date operand as that day at 00:00 UTC
 * (`DateOperands.instantOf`), so the viewer's midnight sent as an instant
 * was the wrong day: in Santiago "13 Oct" ran from the 13th at 03:00Z to
 * the 14th at 02:59Z, leaving out a stored `2026-10-13` and taking in
 * `2026-10-14`.
 */

const SANTIAGO = 'America/Santiago';
const SHANGHAI = 'Asia/Shanghai';

function dueDate(temporal: FieldTemporal = { type: 'date' }): FieldDefinition {
  return { name: 'dueDate', label: 'Due date', kind: 'date', temporal };
}

function compileOne(
  field: FieldDefinition,
  operator: FilterOperatorName,
  value: unknown,
  context: { now: Date; timeZone: string },
) {
  return compileFilter(
    [field],
    {
      op: 'and',
      children: [{ field: field.name, operator, value: value as never }],
    },
    builtinFieldKindRegistry,
    context,
  );
}

const the13th = { type: 'absolute', from: '2026-10-13', to: '2026-10-13' };
/** The 20th at 12:00 UTC: 09:00 in Santiago, 20:00 in Shanghai. */
const noon = new Date('2026-10-20T12:00:00.000Z');

describe('a date field kept as dates', () => {
  it.each([
    ['west of UTC', SANTIAGO],
    ['east of UTC', SHANGHAI],
  ])('is sent the day itself %s', (_, timeZone) => {
    const context = { now: noon, timeZone };
    expect(
      compileOne(dueDate(), FilterOperator.BETWEEN, the13th, context),
    ).toEqual({
      op: FilterOperator.BETWEEN,
      field: 'dueDate',
      lowerBound: '2026-10-13',
      upperBound: '2026-10-13',
    });
    expect(compileOne(dueDate(), FilterOperator.GTE, the13th, context)).toEqual(
      { op: FilterOperator.GTE, field: 'dueDate', value: '2026-10-13' },
    );
    expect(compileOne(dueDate(), FilterOperator.LTE, the13th, context)).toEqual(
      { op: FilterOperator.LTE, field: 'dueDate', value: '2026-10-13' },
    );
  });

  it("is sent the viewer's today just after their midnight, not the UTC day", () => {
    // 00:30 on the 14th in Shanghai is still the 13th at UTC.
    const context = {
      now: new Date('2026-10-13T16:30:00.000Z'),
      timeZone: SHANGHAI,
    };
    expect(
      compileOne(
        dueDate(),
        FilterOperator.BETWEEN,
        { type: 'preset', preset: 'today' },
        context,
      ),
    ).toEqual({
      op: FilterOperator.BETWEEN,
      field: 'dueDate',
      lowerBound: '2026-10-14',
      upperBound: '2026-10-14',
    });
  });

  it('is sent the days a relative window covers, in the zone of the condition', () => {
    // The last 7 days at 09:00 of the 20th in Santiago, today the last of
    // them: the 14th to the 20th.
    expect(
      compileOne(
        dueDate(),
        FilterOperator.BETWEEN,
        { type: 'relative', amount: 7, unit: 'day' },
        { now: noon, timeZone: SANTIAGO },
      ),
    ).toEqual({
      op: FilterOperator.BETWEEN,
      field: 'dueDate',
      lowerBound: '2026-10-14',
      upperBound: '2026-10-20',
    });
    // A condition that pins its own zone is read there.
    expect(
      compileOne(
        dueDate(),
        FilterOperator.BETWEEN,
        { ...the13th, timeZone: SHANGHAI },
        { now: noon, timeZone: SANTIAGO },
      ),
    ).toMatchObject({ lowerBound: '2026-10-13', upperBound: '2026-10-13' });
  });

  it('is sent the day of a drilled day bucket', () => {
    // The bucket of Shanghai's 13th starts at 16:00Z on the 12th.
    const field = dueDate();
    const conditions = drillConditions(
      analysisConfig({
        groups: [
          {
            alias: 'day',
            field: 'dueDate',
            type: AggregationGroupType.DATE_HISTOGRAM,
            unit: AggregationDateUnit.DAY,
            timeZone: SHANGHAI,
          },
        ],
      }),
      [field],
      builtinFieldKindRegistry,
      { day: Date.parse('2026-10-12T16:00:00.000Z') },
      { timeZone: SHANGHAI },
    ) as FilterNode[];
    expect(
      compileFilter(
        [field],
        { op: 'and', children: conditions },
        builtinFieldKindRegistry,
        { now: noon, timeZone: SANTIAGO },
      ),
    ).toEqual({
      op: FilterOperator.BETWEEN,
      field: 'dueDate',
      lowerBound: '2026-10-13',
      upperBound: '2026-10-13',
    });
  });

  it('passes a bound that names no day on as it came', () => {
    // The validator refuses it first; the compiler stays total, as it does
    // for any field of time.
    expect(
      compileOne(
        dueDate(),
        FilterOperator.GTE,
        { type: 'absolute', from: 'someday' },
        { now: noon, timeZone: SANTIAGO },
      ),
    ).toEqual({ op: FilterOperator.GTE, field: 'dueDate', value: 'someday' });
  });

  it('leaves an epoch-kept date field and a datetime field on instants', () => {
    const context = { now: noon, timeZone: SANTIAGO };
    // Santiago is three hours behind UTC in October.
    expect(
      compileOne(
        dueDate({ type: 'epoch' }),
        FilterOperator.BETWEEN,
        the13th,
        context,
      ),
    ).toMatchObject({
      lowerBound: Date.parse('2026-10-13T03:00:00.000Z'),
      upperBound: Date.parse('2026-10-14T02:59:59.999Z'),
    });
    expect(
      compileOne(
        { ...dueDate(), kind: 'datetime' },
        FilterOperator.BETWEEN,
        the13th,
        context,
      ),
    ).toMatchObject({
      lowerBound: '2026-10-13T03:00:00.000Z',
      upperBound: '2026-10-14T02:59:59.999Z',
    });
  });
});
