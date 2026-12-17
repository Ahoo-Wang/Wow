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

import { afterEach, describe, expect, it, vi } from 'vitest';
import type { QueryModelDescriptor } from '../../src/dsl/descriptor.js';
import { FilterOperator } from '../../src/dsl/filter/index.js';
import type { ToolJsonValue } from '../../src/dsl/toolContract.js';
import { validateAggregationInputs } from '../../src/tools/aggregateValidation.js';
import {
  buildFieldLookup,
  buildFilterValidationFeedback,
  validateFilterExpression,
  validateProjection,
  validateSortList,
} from '../../src/tools/descriptorValidation.js';
import { enrichClientError } from '../../src/tools/errorHints.js';
import { createWowClientTools } from '../../src/tools/index.js';
import {
  rejectForbiddenArgs,
  ServiceRegistry,
  toolError,
} from '../../src/tools/serviceRegistry.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

afterEach(() => vi.unstubAllGlobals());

function problemResponse(
  status: number,
  problem: Record<string, unknown>,
): Response {
  return new Response(
    JSON.stringify({
      type: `urn:wow:error:${String(problem.code ?? 'error')}`,
      title: 'Problem',
      status,
      ...problem,
    }),
    {
      status,
      headers: { 'content-type': 'application/problem+json' },
    },
  );
}

describe('wow-client tools self-audit hardening', () => {
  const lookup = buildFieldLookup(TEST_DESCRIPTOR);

  it('validates exhaustive FilterOperator matrix, scope rules, and common LLM typos', () => {
    // Unknown operators & LLM typos
    const notRes = validateFilterExpression(
      { op: 'not', operand: { op: 'eq', field: 'state.status', value: 'A' } },
      TEST_DESCRIPTOR,
      lookup,
    );
    expect(notRes[0]).toContain('nor');
    expect(
      validateFilterExpression({ op: 'all' }, TEST_DESCRIPTOR, lookup)[0],
    ).toContain('match-all');
    expect(
      validateFilterExpression({ op: 'none' }, TEST_DESCRIPTOR, lookup)[0],
    ).toContain('match-none');
    expect(
      validateFilterExpression({ op: 'deleted' }, TEST_DESCRIPTOR, lookup)[0],
    ).toContain('deletion');
    expect(
      validateFilterExpression(
        { op: 'NOT_IN', field: 'state.status', values: ['A'] },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('"not-in"');
    expect(
      validateFilterExpression({ op: 'equals' }, TEST_DESCRIPTOR, lookup)[0],
    ).toContain('Unknown filter operator "equals"');
    expect(
      validateFilterExpression({ op: '@@@' }, TEST_DESCRIPTOR, lookup)[0],
    ).toContain('Unknown filter operator');

    // match-all / match-none stray props
    expect(
      validateFilterExpression({ op: 'match-none' }, TEST_DESCRIPTOR, lookup),
    ).toEqual([]);
    expect(
      validateFilterExpression(
        { op: 'match-all', field: 'state.status' },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('takes no "field"/"value"');

    // Logical singular "operand" typo
    expect(
      validateFilterExpression(
        { op: 'nor', operand: { op: 'eq', field: 'state.status', value: 'X' } },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('not "operand"');

    // Metadata value ops (id, aggregate-id, tenant-id, owner-id, space-id)
    for (const op of [
      FilterOperator.ID,
      FilterOperator.AGGREGATE_ID,
      FilterOperator.TENANT_ID,
      FilterOperator.OWNER_ID,
      FilterOperator.SPACE_ID,
    ]) {
      expect(
        validateFilterExpression({ op, value: 'v-1' }, TEST_DESCRIPTOR, lookup),
      ).toEqual([]);
      expect(
        validateFilterExpression({ op }, TEST_DESCRIPTOR, lookup)[0],
      ).toContain('requires string "value"');
      expect(
        validateFilterExpression(
          { op, field: 'id', value: 'v-1' },
          TEST_DESCRIPTOR,
          lookup,
        )[0],
      ).toContain('takes no "field"');
      expect(
        validateFilterExpression(
          {
            op: 'element-match',
            field: 'state.items',
            predicate: { op, value: 'v-1' },
          },
          TEST_DESCRIPTOR,
          lookup,
        )[0],
      ).toContain('Root filter');
    }

    // Metadata values ops (ids, aggregate-ids)
    for (const op of [FilterOperator.IDS, FilterOperator.AGGREGATE_IDS]) {
      expect(
        validateFilterExpression(
          { op, values: ['a', 'b'] },
          TEST_DESCRIPTOR,
          lookup,
        ),
      ).toEqual([]);
      expect(
        validateFilterExpression(
          { op, value: 'a' },
          TEST_DESCRIPTOR,
          lookup,
        )[0],
      ).toContain('non-empty string array "values"');
      expect(
        validateFilterExpression(
          { op, field: 'id', values: ['a'] },
          TEST_DESCRIPTOR,
          lookup,
        )[0],
      ).toContain('takes no "field"');
      expect(
        validateFilterExpression(
          { op, values: [123] },
          TEST_DESCRIPTOR,
          lookup,
        )[0],
      ).toContain('non-empty string array "values"');
      expect(
        validateFilterExpression(
          {
            op: 'element-match',
            field: 'state.items',
            predicate: { op, values: ['a'] },
          },
          TEST_DESCRIPTOR,
          lookup,
        )[0],
      ).toContain('Root filter');
    }

    // deletion op
    expect(
      validateFilterExpression(
        { op: 'deletion', state: 'active' },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toEqual([]);
    expect(
      validateFilterExpression(
        { op: 'deletion', state: 'DELETED' },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('lowercase "state"');
    expect(
      validateFilterExpression(
        {
          op: 'element-match',
          field: 'state.items',
          predicate: { op: 'deletion', state: 'active' },
        },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('Root filter "deletion"');

    // element-match "filter" typo instead of "predicate"
    expect(
      validateFilterExpression(
        {
          op: 'element-match',
          field: 'state.items',
          filter: { op: 'eq', field: 'sku', value: 'A' },
        },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('use "predicate", not "filter"');

    // search op
    expect(
      validateFilterExpression(
        {
          op: 'search',
          query: 'alice',
          mode: 'phrase',
          fields: ['state.name'],
        },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toEqual([]);
    expect(
      validateFilterExpression(
        { op: 'search', value: 'alice' },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('not "value"');
    expect(
      validateFilterExpression(
        { op: 'search', query: '  ' },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('requires a non-blank string "query"');
    expect(
      validateFilterExpression(
        { op: 'search', query: 'alice', mode: 'PHRASE' },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('"mode" must be "terms" or "phrase"');
    expect(
      validateFilterExpression(
        { op: 'search', query: 'alice', fields: [''] },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('array of non-empty field paths');
    expect(
      validateFilterExpression(
        {
          op: 'element-match',
          field: 'state.items',
          predicate: { op: 'search', query: 'sku' },
        },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('inside "element-match" requires a non-empty "fields"');
    expect(
      validateFilterExpression(
        { op: 'search', query: 'sku', fields: ['sku'] },
        TEST_DESCRIPTOR,
        lookup,
        'state.items',
        'aggregation-element',
      )[0],
    ).toContain('not allowed inside elements[].filter');

    // expression op
    expect(
      validateFilterExpression(
        {
          op: 'expression',
          expression: {
            type: 'date-diff',
            from: 'state.createdAt',
            to: 'state.createdAt',
            unit: 'hour',
          },
          comparison: 'gt',
          value: 2,
        },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toEqual([]);
    const badExpr = validateFilterExpression(
      {
        op: 'expression',
        expression: 'not-object',
        operator: 'gt',
        value: Number.NaN,
      },
      TEST_DESCRIPTOR,
      lookup,
    );
    expect(badExpr.join(' ')).toContain('requires { "expression"');
    expect(badExpr.join(' ')).toContain('not "operator"');
    expect(badExpr.join(' ')).toContain('finite numeric "value"');
    expect(
      validateFilterExpression(
        {
          op: 'expression',
          expression: { type: 'constant', value: 1 },
          comparison: 'eq',
          value: 1,
        },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('must reference at least one field');
    expect(
      validateFilterExpression(
        {
          op: 'element-match',
          field: 'state.items',
          predicate: {
            op: 'expression',
            expression: { type: 'field', field: 'sku' },
            comparison: 'gt',
            value: 1,
          },
        },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('cannot be used inside "element-match"');

    // Scalar equality, comparison, string, list, between, presence, time ops
    expect(
      validateFilterExpression(
        { op: 'eq', field: 'state.status', value: null },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toEqual([]);
    expect(
      validateFilterExpression(
        { op: 'eq', field: 'state.status', value: { nested: true } },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('requires a "value" (scalar or null)');
    expect(
      validateFilterExpression(
        { op: 'gt', field: 'state.amount', value: null },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('requires a "value" (non-null scalar)');
    expect(
      validateFilterExpression(
        { op: 'contains', field: 'state.name', value: 42 },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('requires a "value" (string)');
    expect(
      validateFilterExpression(
        {
          op: 'contains',
          field: 'state.name',
          value: 'a',
          ignoreCase: true,
        },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('not "ignoreCase"');
    expect(
      validateFilterExpression(
        {
          op: 'contains',
          field: 'state.name',
          value: 'a',
          stringComparison: 'CASE_INSENSITIVE',
        },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('"stringComparison" must be');
    expect(
      validateFilterExpression(
        { op: 'in', field: 'state.status', values: ['A', null] },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('non-null scalars');
    expect(
      validateFilterExpression(
        { op: 'between', field: 'state.amount', from: 1, to: 10 },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('"lowerBound" and "upperBound"');
    expect(
      validateFilterExpression(
        { op: 'is-null', field: 'state.status', value: true },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('takes no "value"');
    expect(
      validateFilterExpression(
        { op: 'today', field: 'state.createdAt', value: true, timeZone: ' ' },
        TEST_DESCRIPTOR,
        lookup,
      ).join(' '),
    ).toContain('timeZone');
    expect(
      validateFilterExpression(
        { op: 'before-now', field: 'firstEventTime', offset: '-PT30M' },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toEqual([]);
    expect(
      validateFilterExpression(
        {
          op: 'before-now',
          field: 'state.createdAt',
          value: 123,
          offset: '30m',
          timeZone: '',
        },
        TEST_DESCRIPTOR,
        lookup,
      ).join(' '),
    ).toContain('ISO-8601 duration');
    expect(
      validateFilterExpression(
        { op: 'recent-days', field: 'state.createdAt', value: 7 },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('not "value"');
    expect(
      validateFilterExpression(
        { op: 'between' },
        { ...TEST_DESCRIPTOR, fields: [] },
        buildFieldLookup({ ...TEST_DESCRIPTOR, fields: [] }),
      )[0],
    ).toContain('state.amount');
    expect(
      validateFilterExpression(
        { op: 'today' },
        { ...TEST_DESCRIPTOR, fields: [] },
        buildFieldLookup({ ...TEST_DESCRIPTOR, fields: [] }),
      )[0],
    ).toContain('firstEventTime');

    // validateSortList: order typo, uppercase direction, duplicate field
    const badSort = validateSortList(
      [
        { field: 'state.name', order: 'desc' },
        { field: 'state.amount', direction: 'DESC' },
        { field: 'state.name', direction: 'asc' },
        { field: 'state.name', direction: 'desc' },
      ],
      TEST_DESCRIPTOR,
      lookup,
      false,
    );
    expect(badSort.ok).toBe(false);
    if (!badSort.ok) {
      expect(badSort.issues.join(' ')).toContain('not "order"');
      expect(badSort.issues.join(' ')).toContain('lowercase "desc"');
      expect(badSort.issues.join(' ')).toContain('Duplicate sort field');
    }

    // validateProjection: unknown keys & blank field strings
    const badProj = validateProjection(
      { fields: ['state.name'], include: [''], exclude: ['  '] },
      lookup,
    );
    expect(badProj.ok).toBe(false);
    if (!badProj.ok) {
      expect(badProj.issues.join(' ')).toContain('Unsupported projection');
      expect(badProj.issues.join(' ')).toContain('projection.include');
      expect(badProj.issues.join(' ')).toContain('projection.exclude');
    }

    // buildFilterValidationFeedback with initialScope
    const fb = buildFilterValidationFeedback(
      { op: 'gt', field: 'sku', value: 'A' },
      TEST_DESCRIPTOR,
      lookup,
      'state.items',
    );
    expect(fb.allowedOperators?.sku).toEqual(['eq', 'in']);

    // Valid element-match search with fields, expression without operator typo, non-filterable field on descriptor with no filterable fields
    expect(
      validateFilterExpression(
        {
          op: 'element-match',
          field: 'state.items',
          predicate: { op: 'search', query: 'sku', fields: ['sku'] },
        },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toEqual([]);
    expect(
      validateFilterExpression(
        {
          op: 'expression',
          expression: { type: 'field', field: 'state.amount' },
          comparison: 'BAD',
          value: 1,
        },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('requires lowercase "comparison"');
    const noFilterableDesc: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: [
        {
          ...TEST_DESCRIPTOR.fields[0],
          path: 'state.readonly',
          filter: { operators: [] },
        },
      ],
    };
    expect(
      validateFilterExpression(
        { op: 'eq', field: 'state.readonly', value: 'x' },
        noFilterableDesc,
        buildFieldLookup(noFilterableDesc),
      )[0],
    ).toContain('does not support filtering');
  });

  it('validates exhaustive Aggregation wire-format (groupBy, metrics, derived windows, having, sort)', () => {
    // Non-array elements & groupBy
    const nonArrays = validateAggregationInputs(
      { path: 'state.items' },
      { type: 'terms', field: 'state.status', alias: 's' },
      [{ type: 'count', alias: 'c' }],
    );
    expect(nonArrays.ok).toBe(false);
    if (!nonArrays.ok) {
      expect(nonArrays.issues.join(' ')).toContain(
        '"elements" must be an array',
      );
      expect(nonArrays.issues.join(' ')).toContain(
        '"groupBy" must be an array',
      );
    }

    // groupBy typos & invalid enums/options
    const badGroups = validateAggregationInputs(
      undefined,
      [
        {
          type: 'date_histogram',
          field: 'state.createdAt',
          unit: 'day',
          alias: 'd1',
        },
        { type: 'range', field: 'state.amount', alias: 'r1' },
        {
          type: 'date-histogram',
          field: 'state.createdAt',
          interval: 'day',
          unit: 'DAY',
          timeZone: ' ',
          dense: 'yes',
          scope: 'ROOT',
          alias: 'd2',
        },
        {
          type: 'date-part',
          field: 'state.createdAt',
          part: 'day_of_week',
          timeZone: '',
          dense: 1,
          alias: 'p1',
        },
        {
          type: 'terms',
          field: 'state.status',
          missingKey: '  ',
          alias: 't1',
        },
      ],
      [{ type: 'count', alias: 'c' }],
    );
    expect(badGroups.ok).toBe(false);
    if (!badGroups.ok) {
      const joined = badGroups.issues.join(' ');
      expect(joined).toContain('lowercase kebab-case "date-histogram"');
      expect(joined).toContain('type "range" is not supported');
      expect(joined).toContain('scope "ROOT" must be "element" or "root"');
      expect(joined).toContain('missingKey must be a non-blank string');
      expect(joined).toContain('requires "unit"');
      expect(joined).toContain('requires "part"');
      expect(joined).toContain('timeZone must be a non-blank string');
      expect(joined).toContain('dense must be a boolean');
      expect(badGroups.hints.join(' ')).toContain('not "interval"');
    }

    // metrics typos (sum as type, distinct_count, top-hits, bad orderBy)
    const badMetrics = validateAggregationInputs(undefined, undefined, [
      { type: 'sum', field: 'state.amount', alias: 'total' },
      { type: 'avg' },
      {
        type: 'distinct_count',
        expression: { type: 'field', field: 'state.id' },
        alias: 'dc',
      },
      { type: 'top-hits', field: 'state.name', alias: 'th' },
      { type: 'custom_unknown', alias: 'cu' },
      { type: 'first', field: 'state.name', orderBy: '  ', alias: 'f1' },
    ]);
    expect(badMetrics.ok).toBe(false);
    if (!badMetrics.ok) {
      const joined = badMetrics.issues.join(' ');
      expect(joined).toContain('is a numeric function, not a metric type');
      expect(joined).toContain('lowercase kebab-case "distinct-count"');
      expect(joined).toContain('use "first", "last", or "any"');
      expect(joined).toContain('type "custom_unknown" is not supported');
      expect(joined).toContain('orderBy must be a non-empty string');
    }

    // derived windows: running, previous, total, rank
    const badWindows = validateAggregationInputs(
      undefined,
      [
        {
          type: 'date-histogram',
          field: 'state.createdAt',
          unit: 'day',
          alias: 'day',
        },
      ],
      [
        { type: 'count', alias: 'cnt' },
        {
          type: 'derived',
          alias: 'w1',
          expression: {
            type: 'running',
            metric: 'cnt',
            within: [123],
            order: { field: 'day', direction: 'UP' },
            frame: 0,
            function: 'min',
          },
        },
        {
          type: 'derived',
          alias: 'w2',
          expression: {
            type: 'previous',
            metric: 'cnt',
            along: '',
            shift: -1,
            period: 'decade',
          },
        },
        {
          type: 'derived',
          alias: 'w3',
          expression: { type: 'rank', metric: 'cnt', direction: 'UP' },
        },
      ],
    );
    expect(badWindows.ok).toBe(false);
    if (!badWindows.ok) {
      const joined = badWindows.issues.join(' ');
      expect(joined).toContain('.within must be an array');
      expect(joined).toContain('requires "order"');
      expect(joined).toContain('.frame must be a positive integer');
      expect(joined).toContain('.function must be "sum" or "avg"');
      expect(joined).toContain('requires a non-empty string "along"');
      expect(joined).toContain('.shift must be a positive integer');
      expect(joined).toContain('.period must be one of');
      expect(joined).toContain('.direction must be "asc" or "desc"');
    }

    // having validation: without groupBy, typos, bounds, alias checks
    const havingNoGroup = validateAggregationInputs(
      undefined,
      undefined,
      [{ type: 'count', alias: 'cnt' }],
      { type: 'condition', metric: 'cnt', operator: 'gt', value: 1 },
    );
    expect(havingNoGroup.ok).toBe(false);
    if (!havingNoGroup.ok) {
      expect(havingNoGroup.issues[0]).toContain(
        'requires at least one entry in "groupBy"',
      );
    }

    const badHaving = validateAggregationInputs(
      undefined,
      [{ type: 'terms', field: 'state.status', alias: 'status' }],
      [
        { type: 'count', alias: 'cnt' },
        { type: 'any', field: 'state.name', alias: 'sampleName' },
      ],
      {
        type: 'and',
        operands: [
          { type: 'condition', field: 'cnt', op: 'gt', value: Number.NaN },
          { type: 'condition', metric: 'status', operator: 'gt', value: '10' },
          { type: 'condition', metric: 'missing', operator: 'gt', value: 1 },
          { type: 'condition', metric: 'sampleName', operator: 'eq', value: 1 },
          { type: 'between', metric: 'cnt', lowerBound: 1, upperBound: 10 },
          { type: 'between', metric: 'cnt', lower: 50, upper: 10 },
          { type: 'in', metric: 'cnt', value: [1, 2] },
          { type: 'is-null', metric: 'cnt', negated: 'true' },
          { type: 'or', children: [] },
        ],
      },
    );
    expect(badHaving.ok).toBe(false);
    if (!badHaving.ok) {
      const joined = badHaving.issues.join(' ');
      expect(joined).toContain('use "metric", not "field" or "alias"');
      expect(joined).toContain('use "operator", not "op"');
      expect(joined).toContain('requires a finite numeric "value"');
      expect(joined).toContain('references a groupBy alias');
      expect(joined).toContain('must reference a declared metric alias');
      expect(joined).toContain('cannot reference an "any", "first", or "last"');
      expect(joined).toContain('not "lowerBound"/"upperBound"');
      expect(joined).toContain('must not exceed "upper"');
      expect(joined).toContain('use "values" array, not "value"');
      expect(joined).toContain('"negated" must be a boolean');
      expect(joined).toContain('use "operands", not "children"');
    }

    // Valid having with exact-text numeric string passes, plus valid derived windows
    const validHaving = validateAggregationInputs(
      [{ path: 'state.items', filter: 'non-object-filter' }],
      [
        {
          type: 'date-histogram',
          field: 'state.createdAt',
          unit: 'day',
          alias: 'day',
          scope: 'root',
        },
      ],
      [
        { type: 'count', alias: 'cnt' },
        {
          type: 'derived',
          alias: 'runSum',
          expression: {
            type: 'running',
            metric: 'cnt',
            within: ['day'],
            order: { field: 'cnt', direction: 'desc' },
            frame: 7,
            function: 'sum',
          },
        },
        {
          type: 'derived',
          alias: 'prevCnt',
          expression: {
            type: 'previous',
            metric: 'cnt',
            along: 'day',
            shift: 1,
            period: 'week',
          },
        },
        {
          type: 'derived',
          alias: 'rk',
          expression: {
            type: 'rank',
            metric: 'cnt',
            within: ['day'],
            direction: 'asc',
          },
        },
      ],
      {
        type: 'and',
        operands: [
          { type: 'condition', metric: 'cnt', operator: 'gte', value: '100' },
          { type: 'between', metric: 'cnt', lower: 1, upper: 500 },
          { type: 'in', metric: 'cnt', values: [10, '20'] },
          { type: 'is-null', metric: 'cnt' },
          { type: 'is-null', metric: 'cnt', negated: true },
        ],
      },
    );
    expect(validHaving.ok).toBe(true);

    // sort[] typos (alias, order, uppercase, duplicate, non-object, without groupBy)
    const badSortAgg = validateAggregationInputs(
      undefined,
      undefined,
      [{ type: 'count', alias: 'cnt' }],
      undefined,
      [
        null,
        { alias: 'cnt', direction: 'desc' },
        { field: 'cnt', order: 'desc' },
        { field: 'cnt', direction: 'DESC' },
        { field: 'cnt', direction: 'desc' },
        { field: 'cnt', direction: 'asc' },
      ],
    );
    expect(badSortAgg.ok).toBe(false);
    if (!badSortAgg.ok) {
      const joined = badSortAgg.issues.join(' ');
      expect(joined).toContain(
        '"sort" requires at least one entry in "groupBy"',
      );
      expect(joined).toContain('uses "field" (not "alias")');
      expect(joined).toContain(
        'uses "direction" ("asc" | "desc"), not "order"',
      );
      expect(joined).toContain('must be lowercase "desc"');
      expect(joined).toContain('is duplicated');
    }
  });

  it('enriches all high-frequency backend QueryErrorCodes, wow.* problem codes, and HTTP statuses', () => {
    // Violation code unknown-field without English regex message
    const unknownField = enrichClientError(
      toolError('validation_failed', 'Rejected', {
        details: {
          status: 400,
          violations: [{ code: 'unknown-field', path: 'state.amnt' }],
        },
      }),
      { descriptor: TEST_DESCRIPTOR },
    );
    expect(unknownField.hints?.join(' ')).toContain('state.amount');

    // unsupported-capability with descriptor field (has operators + groups + functions)
    const unsupWithCaps = enrichClientError(
      toolError('validation_failed', 'Rejected', {
        details: {
          status: 400,
          violations: [
            { code: 'unsupported-capability', path: 'state.amount' },
          ],
        },
      }),
      { descriptor: TEST_DESCRIPTOR },
    );
    expect(unsupWithCaps.hints?.join(' ')).toContain('filter:');
    expect(unsupWithCaps.hints?.join(' ')).toContain('groups:');
    expect(unsupWithCaps.hints?.join(' ')).toContain('functions:');

    // unsupported-capability with field having no capabilities, and with unknown field
    const emptyCapDesc: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: [
        {
          ...TEST_DESCRIPTOR.fields[0],
          path: 'state.opaque',
          filter: { operators: [] },
          aggregate: undefined,
        },
      ],
    };
    const unsupEmpty = enrichClientError(
      toolError('validation_failed', 'Rejected', {
        details: {
          status: 400,
          violations: [
            { code: 'unsupported-capability', path: 'state.opaque' },
            { code: 'unsupported-capability', path: 'state.missing' },
          ],
        },
      }),
      { descriptor: emptyCapDesc },
    );
    expect(unsupEmpty.hints?.length).toBeGreaterThanOrEqual(2);

    // unsupported-capability without descriptor context
    const unsupNoDesc = enrichClientError(
      toolError('validation_failed', 'Rejected', {
        details: {
          status: 400,
          violations: [
            { code: 'unsupported-capability', path: 'state.amount' },
          ],
        },
      }),
    );
    expect(unsupNoDesc.hints?.[0]).toContain('model_descriptor');

    // value-mismatch with enum field, non-enum field, and unknown field
    const enumDesc: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: [
        {
          ...TEST_DESCRIPTOR.fields[0],
          path: 'state.status',
          enum: [{ value: 'PAID' }, { value: 'CANCELLED' }],
        },
        {
          ...TEST_DESCRIPTOR.fields[0],
          path: 'state.amount',
          enum: undefined,
        },
      ],
    };
    const valMismatch = enrichClientError(
      toolError('validation_failed', 'Rejected', {
        details: {
          status: 400,
          violations: [
            { code: 'value-mismatch', path: 'state.status' },
            { code: 'value-mismatch', path: 'state.amount' },
            { code: 'value-mismatch', path: 'state.unknown' },
          ],
        },
      }),
      { descriptor: enumDesc },
    );
    expect(valMismatch.hints?.join(' ')).toContain('PAID, CANCELLED');
    expect(valMismatch.hints?.join(' ')).toContain('state.amount');
    expect(valMismatch.hints?.join(' ')).toContain('outside the field type');

    // VIOLATION_HINTS coverage
    for (const code of [
      'unknown-type',
      'count-requires-filter',
      'too-many-groups',
      'invalid-cursor',
      'metric-filter-search',
      'replay-too-long',
      'storage-unsupported',
    ]) {
      const res = enrichClientError(
        toolError('validation_failed', 'Bad query', {
          details: { status: 400, violations: [{ code, path: 'filter' }] },
        }),
      );
      expect(res.hints?.length).toBeGreaterThan(0);
    }

    // PROBLEM_CODE_HINTS via problemCode and errorCode
    const deleted = enrichClientError(
      toolError('failed', 'Deleted', {
        details: { status: 410, problemCode: 'wow.aggregate.deleted' },
      }),
    );
    expect(deleted.hints?.[0]).toContain('RestoreAggregate');

    const cmdUnhandled = enrichClientError(
      toolError('failed', 'Unhandled', {
        details: { errorCode: 'wow.command.unhandled' },
      }),
    );
    expect(cmdUnhandled.hints?.[0]).toContain('catalog_discover');

    // Status 409/429 with known problemCode should not duplicate fallback hint
    const exists409 = enrichClientError(
      toolError('conflict', 'Exists', {
        details: { status: 409, problemCode: 'wow.aggregate.exists' },
      }),
    );
    expect(exists409.hints).toHaveLength(1);
    const rate429 = enrichClientError(
      toolError('failed', 'Rate limited', {
        details: { status: 429, problemCode: 'wow.request.rate-limited' },
      }),
    );
    expect(rate429.hints).toHaveLength(1);

    // HTTP status fallbacks without problemCode (410, 412, 422, 429, 503, 504)
    for (const [status, expected] of [
      [410, 'RestoreAggregate'],
      [412, 'wow_query(mode: "state")'],
      [422, 'rejected'],
      [429, 'rate-limited'],
      [503, 'temporarily unavailable'],
      [504, 'timed out'],
    ] as const) {
      const res = enrichClientError(
        toolError('failed', 'HTTP error', { details: { status } }),
      );
      expect(res.hints?.join(' ')).toContain(expected);
    }

    // Non-string violation code safely ignored
    const badViolation = enrichClientError(
      toolError('validation_failed', 'Bad', {
        details: {
          status: 400,
          violations: [{ code: 123 as unknown as string }],
        },
      }),
    );
    expect(badViolation.hints?.length).toBeGreaterThan(0);
  });

  it('enforces hints on wow_query pagination/stateOptions/aggregateId, wow_aggregate limits/elements, command, catalog, route, and ServiceRegistry', async () => {
    const signal = new AbortController().signal;
    let routeFailMode = false;
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      if (routeFailMode) {
        return problemResponse(503, {
          code: 'wow.storage.unavailable',
          detail: 'Storage offline',
        });
      }
      return jsonResponse({ list: [], total: 0, exact: true, rows: [] });
    });
    const fetcher = testFetcher();

    // ServiceRegistry & rejectForbiddenArgs hints
    const forbidden = rejectForbiddenArgs({ headers: {} });
    expect(forbidden?.hints?.length).toBeGreaterThan(0);

    const emptyReg = new ServiceRegistry({});
    const emptyRes = emptyReg.resolve();
    expect(emptyRes.ok).toBe(false);
    if (!emptyRes.ok) expect(emptyRes.error.hints?.length).toBeGreaterThan(0);
    const unknownOnEmpty = emptyReg.resolve('crm');
    expect(unknownOnEmpty.ok).toBe(false);
    if (!unknownOnEmpty.ok) {
      expect(unknownOnEmpty.error.hints?.[0]).toContain('No Wow services');
    }

    const multiReg = new ServiceRegistry({
      a: { fetcher, manifest: TEST_MANIFEST },
      b: { fetcher, manifest: TEST_MANIFEST },
    });
    const ambRes = multiReg.resolve();
    expect(ambRes.ok).toBe(false);
    if (!ambRes.ok)
      expect(ambRes.error.hints?.[0]).toContain('Specify "service"');
    const unkRes = multiReg.resolve('c');
    expect(unkRes.ok).toBe(false);
    if (!unkRes.ok) expect(unkRes.error.hints?.[0]).toContain('a, b');

    const tools = createWowClientTools({
      services: { crm: { fetcher, manifest: TEST_MANIFEST } },
      includeCatalogTool: true,
      commandPolicy: {
        enabled: true,
        allowedCommands: ['crm.customer.UpdateCustomer'],
      },
      routePolicy: {
        enabled: true,
        allowedRoutes: ['crm:summary', 'crm:exportNotes', 'crm:syncWebhook'],
        allowWriteMethods: false,
      },
    });
    const byName = Object.fromEntries(tools.map(t => [t.name, t]));
    const query = byName.wow_query;
    const aggregate = byName.wow_aggregate;
    const command = byName.wow_command_execute;
    const route = byName.wow_service_route;
    const catalog = byName.catalog_discover;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    // wow_query: pagination & stateOptions & path-unsafe aggregateId
    const badPaginations: ToolJsonValue[] = [
      'bad',
      { page: 1 },
      { index: 0 },
      { size: 0 },
      { totalMode: 'EXACT' },
      { cursor: 123 },
    ];
    for (const badPagination of badPaginations) {
      const res = (await query.execute(
        { target, mode: 'paged', pagination: badPagination },
        { signal },
      )) as Record<string, unknown>;
      expect(res.ok).toBe(false);
      expect((res.hints as string[])?.length).toBeGreaterThan(0);
    }

    const badStateOptsList: ToolJsonValue[] = [
      'bad',
      { from: 1 },
      { version: 0 },
      { at: '  ' },
      { includeState: 'yes' },
      { fromVersion: 5, toVersion: 2 },
    ];
    for (const badStateOpts of badStateOptsList) {
      const res = (await query.execute(
        {
          target,
          mode: 'trace',
          aggregateId: 'c-1',
          stateOptions: badStateOpts,
        },
        { signal },
      )) as Record<string, unknown>;
      expect(res.ok).toBe(false);
      expect((res.hints as string[])?.length).toBeGreaterThan(0);
    }

    const dotId = (await query.execute(
      { target, mode: 'state', aggregateId: '..' },
      { signal },
    )) as Record<string, unknown>;
    expect(dotId.ok).toBe(false);
    expect(dotId.message).toContain('cannot be "." or ".."');

    // wow_aggregate: aggregations typo, invalid limit, invalid elements[].filter
    const aggTypo = (await aggregate.execute(
      { target, aggregations: [{ type: 'count', alias: 'c' }] },
      { signal },
    )) as Record<string, unknown>;
    expect(aggTypo.ok).toBe(false);
    expect((aggTypo.hints as string[])[0]).toContain(
      'Rename "aggregations" to "metrics"',
    );

    const badLimit = (await aggregate.execute(
      { target, metrics: [{ type: 'count', alias: 'c' }], limit: 0 },
      { signal },
    )) as Record<string, unknown>;
    expect(badLimit.ok).toBe(false);
    expect(badLimit.message).toContain('Invalid limit');

    const badElemFilter = (await aggregate.execute(
      {
        target,
        elements: [
          {
            path: 'state.items',
            filter: { op: 'gt', field: 'sku', value: 'A' },
          },
        ],
        metrics: [{ type: 'count', alias: 'c' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(badElemFilter.ok).toBe(false);
    expect(badElemFilter.message).toContain('elements[0].filter');
    expect(
      (badElemFilter.details as Record<string, unknown>).allowedOperators,
    ).toBeDefined();

    // wow_command_execute: waitStage typo & invalid aggregateId
    const waitStageErr = (await command.execute(
      { command: 'crm.customer.UpdateCustomer', waitStage: 'committed' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(waitStageErr.ok).toBe(false);
    expect(waitStageErr.message).toContain('not "waitStage"');

    const badCmdAggId = (await command.execute(
      { command: 'crm.customer.UpdateCustomer', aggregateId: '..' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(badCmdAggId.ok).toBe(false);
    expect(badCmdAggId.message).toContain('cannot be "." or ".."');

    // catalog_discover: invalid scope, target instead of model, invalid model, context command suggestion
    const badScope = (await catalog.execute(
      { action: 'list', scope: 'tables' },
      { signal },
    )) as Record<string, unknown>;
    expect(badScope.ok).toBe(false);
    expect((badScope.hints as string[])[0]).toContain('Set scope to one of');

    const targetTypo = (await catalog.execute(
      { action: 'model_descriptor', target },
      { signal },
    )) as Record<string, unknown>;
    expect(targetTypo.ok).toBe(false);
    expect((targetTypo.hints as string[])[0]).toContain(
      'Rename "target" to "model"',
    );

    const badModelKind = (await catalog.execute(
      {
        action: 'model_descriptor',
        model: { kind: 'table', context: 'crm', name: 'customer' },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(badModelKind.ok).toBe(false);
    expect((badModelKind.hints as string[])?.length).toBeGreaterThan(0);

    const ctxCmdSuggest = (await catalog.execute(
      { action: 'command_schema', command: 'RunSync' },
      { signal },
    )) as Record<string, unknown>;
    expect(ctxCmdSuggest.ok).toBe(false);
    expect((ctxCmdSuggest.hints as string[])[0]).toContain('wow.job.RunSync');

    // wow_service_route: every toolError path has hints & backend error enrichment
    const unconfirmed = (await route.execute(
      { context: 'crm', route: 'summary' },
      { signal },
    )) as Record<string, unknown>;
    expect(unconfirmed.ok).toBe(false);
    expect((unconfirmed.hints as string[])?.length).toBeGreaterThan(0);

    const routeNotAllowed = (await route.execute(
      { context: 'crm', route: 'unknownRoute' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(routeNotAllowed.ok).toBe(false);
    expect((routeNotAllowed.hints as string[])[0]).toContain('Allowed routes');

    const noAllowlistTools = createWowClientTools({
      services: {
        crm: { fetcher, allowManifestFetch: false },
      },
      routePolicy: { enabled: true, allowedRoutes: [] },
    });
    const noAllowRoute = noAllowlistTools.find(
      t => t.name === 'wow_service_route',
    )!;
    const emptyAllowRes = (await noAllowRoute.execute(
      { context: 'crm', route: 'any' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(emptyAllowRes.ok).toBe(false);
    expect((emptyAllowRes.hints as string[])[0]).toContain('routePolicy');

    const routeBadCtx = (await route.execute(
      { context: '', route: 'summary' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect((routeBadCtx.hints as string[])?.length).toBeGreaterThan(0);

    const routeBadName = (await route.execute(
      { context: 'crm', route: '' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect((routeBadName.hints as string[])?.length).toBeGreaterThan(0);

    const routeBadPath = (await route.execute(
      { context: 'crm', route: 'summary', pathParams: 'bad' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect((routeBadPath.hints as string[])?.length).toBeGreaterThan(0);

    const routeBadQuery = (await route.execute(
      { context: 'crm', route: 'summary', query: { a: {} } },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect((routeBadQuery.hints as string[])?.length).toBeGreaterThan(0);

    const routeBadBody = (await route.execute(
      { context: 'crm', route: 'summary', body: 'bad' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect((routeBadBody.hints as string[])?.length).toBeGreaterThan(0);

    const routeWriteBlocked = (await route.execute(
      { context: 'crm', route: 'syncWebhook' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(routeWriteBlocked.code).toBe('forbidden');
    expect((routeWriteBlocked.hints as string[])?.length).toBeGreaterThan(0);

    const routeMissingPathParam = (await route.execute(
      { context: 'crm', route: 'summary' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(routeMissingPathParam.code).toBe('validation_failed');
    expect((routeMissingPathParam.hints as string[])?.length).toBeGreaterThan(
      0,
    );

    const routeMissingQueryParam = (await route.execute(
      { context: 'crm', route: 'exportNotes' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(routeMissingQueryParam.code).toBe('validation_failed');
    expect((routeMissingQueryParam.hints as string[])?.length).toBeGreaterThan(
      0,
    );

    const routeStale = (await route.execute(
      {
        context: 'crm',
        route: 'summary',
        pathParams: { day: '2026-01-01' },
      },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(routeStale.code).toBe('stale_confirmation');
    expect((routeStale.hints as string[])?.length).toBeGreaterThan(0);

    // Backend error enrichment on wow_service_route
    routeFailMode = true;
    const failRouteTool = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      routePolicy: {
        enabled: true,
        allowedRoutes: ['crm:summary'],
      },
    }).find(t => t.name === 'wow_service_route')!;
    const routeArgs = {
      context: 'crm',
      route: 'summary',
      pathParams: { day: '2026-01-01' },
    };
    await failRouteTool.confirmation!(routeArgs, { signal, callId: 'r-1' });
    const routeErr = (await failRouteTool.execute(routeArgs, {
      signal,
      callId: 'r-1',
      confirmedAt: Date.now(),
    })) as Record<string, unknown>;
    expect(routeErr.ok).toBe(false);
    expect((routeErr.hints as string[])?.[0]).toContain(
      'temporarily unavailable',
    );
  });
});
