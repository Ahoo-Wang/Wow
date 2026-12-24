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
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { cleanup, render } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  projectAnalysis,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type FieldDefinition,
  type FilterTree,
  type RecordData,
} from '../src/index.js';
import { describeFilter } from '../src/filter/describe.js';
import { drillGroups } from '../src/analysis/drill.js';
import { DEFAULT_MISSING_KEY } from '../src/analysis/defaults.js';
import { plainFile } from '../src/runtime/viewFile.js';
import {
  AnalysisChart,
  ViewSurface,
  en,
  zhCN,
  type MessageFormatters,
} from '../src/ui/index.js';
import { groupText } from '../src/ui/analysis/DrillMenu.js';
import { analysisFile } from '../src/ui/analysis/exportOffer.js';
import { analysisCellText } from '../src/ui/analysis/tableColumns.js';
import {
  formatIssue,
  formatMessage,
  type ViewMessages,
} from '../src/ui/kit/messages.js';
import { summaryText } from '../src/ui/kit/summary.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';

afterEach(cleanup);

function formatters(catalogue: ViewMessages): MessageFormatters {
  return {
    label: (key, params, fallback) => {
      const found = formatMessage(catalogue, key, params);
      return found === key && fallback !== undefined ? fallback : found;
    },
    say: value => value,
    issue: found => formatIssue(catalogue, found),
    issues: found => found.map(each => formatIssue(catalogue, each)).join(' '),
  };
}

const EN = formatters(en);
const ZH = formatters(zhCN);

const FIELDS: FieldDefinition[] = [
  { name: 'warehouse', label: 'Warehouse', kind: 'string' },
  {
    name: 'status',
    label: 'Status',
    kind: 'enum',
    options: [
      { value: 'PAID', label: 'Paid' },
      { value: '', label: '' },
    ],
  },
  {
    name: 'namedStatus',
    label: 'Named Status',
    kind: 'enum',
    options: [{ value: '', label: 'Unassigned' }],
  },
  {
    name: 'customer',
    label: 'Customer',
    kind: 'reference',
    remote: 'customers',
  },
  { name: 'tags', label: 'Tags', kind: 'array' },
];

const tree = (...children: FilterTree['children']): FilterTree => ({
  op: 'and',
  children,
});

describe('conditions on the empty string (#10560)', () => {
  it('describes string IS_EMPTY_STRING and IS_NOT_EMPTY_STRING without looking at the value', () => {
    for (const [operator, english, chinese] of [
      [
        FilterOperator.IS_EMPTY_STRING,
        'Warehouse is blank',
        'Warehouse 是空字符串',
      ],
      [
        FilterOperator.IS_NOT_EMPTY_STRING,
        'Warehouse is not blank',
        'Warehouse 不是空字符串',
      ],
    ] as const) {
      const byHand = describeFilter(
        FIELDS,
        tree({ field: 'warehouse', operator, value: '' }),
        builtinFieldKindRegistry,
      );
      const fromAssistant = describeFilter(
        FIELDS,
        tree({ field: 'warehouse', operator, value: null }),
        builtinFieldKindRegistry,
      );

      expect(fromAssistant).toEqual(byHand);
      expect(byHand[0]?.text).toBe(english);
      expect(byHand[0]?.value).toEqual({ kind: 'none' });
      expect(summaryText(byHand[0]!, EN, {})).toBe(english);
      expect(summaryText(byHand[0]!, ZH, {})).toBe(chinese);
      expect(summaryText(fromAssistant[0]!, EN, {})).toBe(english);
      expect(summaryText(fromAssistant[0]!, ZH, {})).toBe(chinese);
    }
  });

  it('says the empty string as blank text for enum, reference, array and string values in both languages', () => {
    const cases: {
      name: string;
      leaf: FilterTree['children'][number];
      text: string;
      en: string;
      zh: string;
    }[] = [
      {
        name: 'enum without a label for empty string',
        leaf: { field: 'status', operator: FilterOperator.IN, value: [''] },
        text: 'Status is any of (blank)',
        en: 'Status is (blank)',
        zh: 'Status 是 （空字符串）',
      },
      {
        name: 'enum mixing empty string and a named option',
        leaf: {
          field: 'status',
          operator: FilterOperator.IN,
          value: ['', 'PAID'],
        },
        text: 'Status is any of (blank), Paid',
        en: 'Status is any of (blank), Paid',
        zh: 'Status 属于 （空字符串）、Paid',
      },
      {
        name: 'enum with an explicit label for empty string',
        leaf: {
          field: 'namedStatus',
          operator: FilterOperator.IN,
          value: [''],
        },
        text: 'Named Status is any of Unassigned',
        en: 'Named Status is Unassigned',
        zh: 'Named Status 是 Unassigned',
      },
      {
        name: 'reference whose label is empty',
        leaf: {
          field: 'customer',
          operator: FilterOperator.IN,
          value: { items: [{ id: '', label: '' }] },
        },
        text: 'Customer is any of (blank)',
        en: 'Customer is (blank)',
        zh: 'Customer 是 （空字符串）',
      },
      {
        name: 'reference with an explicit label for empty id',
        leaf: {
          field: 'customer',
          operator: FilterOperator.IN,
          value: { items: [{ id: '', label: 'Walk-in' }] },
        },
        text: 'Customer is any of Walk-in',
        en: 'Customer is Walk-in',
        zh: 'Customer 是 Walk-in',
      },
      {
        name: 'reference with a non-empty id and empty label falls back to id',
        leaf: {
          field: 'customer',
          operator: FilterOperator.IN,
          value: { items: [{ id: 'c-1', label: '' }] },
        },
        text: 'Customer is any of c-1',
        en: 'Customer is c-1',
        zh: 'Customer 是 c-1',
      },
      {
        name: 'array IN empty string',
        leaf: { field: 'tags', operator: FilterOperator.IN, value: [''] },
        text: 'Tags has any of (blank)',
        en: 'Tags has any of (blank)',
        zh: 'Tags 含有其中任一 （空字符串）',
      },
      {
        name: 'array NOT_IN empty string',
        leaf: { field: 'tags', operator: FilterOperator.NOT_IN, value: [''] },
        text: 'Tags has none of (blank)',
        en: 'Tags has none of (blank)',
        zh: 'Tags 不含其中任何一个 （空字符串）',
      },
      {
        name: 'array CONTAINS_ALL empty string',
        leaf: {
          field: 'tags',
          operator: FilterOperator.CONTAINS_ALL,
          value: [''],
        },
        text: 'Tags has all of (blank)',
        en: 'Tags has all of (blank)',
        zh: 'Tags 含有全部 （空字符串）',
      },
      {
        name: 'string IN empty string',
        leaf: {
          field: 'warehouse',
          operator: FilterOperator.IN,
          value: [''],
        },
        text: 'Warehouse is any of (blank)',
        en: 'Warehouse is (blank)',
        zh: 'Warehouse 是 （空字符串）',
      },
    ];

    // Direct call to stringFieldKind.describe on EQ '' (which describeFilter
    // treats as an unfilled blank leaf, so only direct kind calls reach it).
    const directEq = builtinFieldKindRegistry.get('string')!.describe({
      leaf: { field: 'warehouse', operator: FilterOperator.EQ, value: '' },
      field: FIELDS[0]!,
      fields: FIELDS,
      kinds: builtinFieldKindRegistry,
    });
    expect(directEq.text).toBe('Warehouse is (blank)');
    expect(
      summaryText(
        {
          path: ['children', 0],
          text: directEq.text,
          unresolved: false,
          field: 'warehouse',
          label: 'Warehouse',
          kind: 'string',
          operator: FilterOperator.EQ,
          value: directEq.value,
        },
        EN,
        {},
      ),
    ).toBe('Warehouse is (blank)');
    expect(
      summaryText(
        {
          path: ['children', 0],
          text: directEq.text,
          unresolved: false,
          field: 'warehouse',
          label: 'Warehouse',
          kind: 'string',
          operator: FilterOperator.EQ,
          value: directEq.value,
        },
        ZH,
        {},
      ),
    ).toBe('Warehouse 是 （空字符串）');

    for (const entry of cases) {
      const [item] = describeFilter(
        FIELDS,
        tree(entry.leaf),
        builtinFieldKindRegistry,
      );
      expect(item?.text, entry.name).toBe(entry.text);
      expect(summaryText(item!, EN, {}), `${entry.name} (en)`).toBe(entry.en);
      expect(summaryText(item!, ZH, {}), `${entry.name} (zh)`).toBe(entry.zh);
    }
  });

  it('names the group of empty string in drill menu headings, table cells, charts and exports', () => {
    const base = ordersDefinition();
    const def: DataViewDefinition = ordersDefinition({
      fields: [...base.fields, ...FIELDS.filter(f => f.name !== 'warehouse')],
      analysis: {
        ...base.analysis!,
        fields: [
          ...base.analysis!.fields,
          ...['status', 'namedStatus', 'customer', 'tags'].map(field => ({
            field,
            groups: [AggregationGroupType.TERMS],
            functions: [],
          })),
        ],
      },
    });
    const labels = {
      label: () => ({ status: 'unresolved' as const }),
      text: (_remote: string, id: string | number) => String(id),
      subscribe: () => () => {},
      version: 0,
    };

    const forField = (field: string, missingKey?: string): AnalysisViewConfig =>
      analysisConfig({
        groups: [
          {
            alias: field,
            field,
            type: AggregationGroupType.TERMS,
            ...(missingKey ? { missingKey } : {}),
          },
        ],
        metrics: [
          { type: AggregationMetricType.COUNT, alias: 'orders' },
          {
            type: AggregationMetricType.ANY,
            alias: 'note',
            field: 'warehouse',
          },
        ],
        layout: 'chart',
        chart: {
          type: 'bar',
          cartesian: { x: field, series: [{ metric: 'orders' }] },
        },
      });

    // Drill menu headings for the '' group across kinds.
    for (const [field, expectedEn, expectedZh] of [
      ['warehouse', 'Warehouse is blank', 'Warehouse 是空字符串'],
      ['status', 'Status is (blank)', 'Status 是 （空字符串）'],
      ['customer', 'Customer is (blank)', 'Customer 是 （空字符串）'],
      ['tags', 'Tags has any of (blank)', 'Tags 含有其中任一 （空字符串）'],
    ] as const) {
      const cfg = forField(field);
      const groups = drillGroups(
        cfg,
        FIELDS,
        builtinFieldKindRegistry,
        { [field]: '' },
        { timeZone: 'UTC', labelOf: (_remote, id) => String(id) },
      );
      expect(groups).toHaveLength(1);
      const described = describeFilter(
        FIELDS,
        { op: 'and', children: groups![0]!.conditions },
        builtinFieldKindRegistry,
      );
      expect(
        groupText({ ...groups![0]!, conditions: described }, EN, { labels }),
      ).toBe(expectedEn);
      expect(
        groupText({ ...groups![0]!, conditions: described }, ZH, { labels }),
      ).toBe(expectedZh);
    }

    // Analysis table cell, chart reading, UI export and headless export for '' vs missing vs named ''.
    for (const field of ['warehouse', 'status', 'customer', 'tags'] as const) {
      const cfg = forField(field, DEFAULT_MISSING_KEY);
      const rows: RecordData[] = [
        { [field]: '', orders: 4, note: '' },
        { [field]: DEFAULT_MISSING_KEY, orders: 2, note: '' },
      ];
      const view = projectAnalysis(def, cfg, rows);
      const groupCol = view.columns.find(c => c.alias === field)!;
      const metricCol = view.columns.find(c => c.alias === 'note')!;

      expect(analysisCellText('', groupCol, EN, { labels })).toBe('(blank)');
      expect(analysisCellText('', groupCol, ZH, { labels })).toBe(
        '（空字符串）',
      );
      // Missing group remains distinct from empty string.
      expect(
        analysisCellText(DEFAULT_MISSING_KEY, groupCol, EN, { labels }),
      ).toBe('(empty)');
      expect(
        analysisCellText(DEFAULT_MISSING_KEY, groupCol, ZH, { labels }),
      ).toBe('（空）');
      // Metric cell with '' is not rewritten as a group label.
      expect(analysisCellText('', metricCol, EN, { labels })).toBe('');

      // UI CSV export agrees with the table cell.
      expect(analysisFile(view, EN, { labels }).rows[0]?.[0]).toBe('(blank)');
      expect(analysisFile(view, ZH, { labels }).rows[0]?.[0]).toBe(
        '（空字符串）',
      );

      // Headless CSV export (plainFile, used by wow-ai-tools) agrees too.
      const plainEn = plainFile(view.rows, view.columns, {
        context: { locale: 'en', labels },
        other: String,
        shown: view.rows,
        withholds: () => false,
        unsaid: () => false,
      });
      const plainZh = plainFile(view.rows, view.columns, {
        context: { locale: 'zh-CN', labels },
        other: String,
        shown: view.rows,
        withholds: () => false,
        unsaid: () => false,
      });
      expect(plainEn.text).toContain('(blank)');
      expect(plainZh.text).toContain('（空字符串）');
    }

    // Chart reading shows (blank) / （空字符串） for the '' group.
    const chartView = projectAnalysis(def, forField('customer'), [
      { customer: '', orders: 4, note: '' },
      { customer: 'c-1', orders: 9, note: 'ok' },
    ]);
    render(
      <ViewSurface messages={zhCN}>
        <AnalysisChart
          data={chartView.chart!}
          spec={forField('customer').chart}
          columns={chartView.columns}
        />
      </ViewSurface>,
    );
    expect(
      document.querySelector('[data-slot="chart-reading"]')?.textContent,
    ).toContain('（空字符串）');

    // Enum with an explicit non-empty label for '' keeps its declared label.
    const namedView = projectAnalysis(def, forField('namedStatus'), [
      { namedStatus: '', orders: 3, note: '' },
    ]);
    const namedCol = namedView.columns.find(c => c.alias === 'namedStatus')!;
    expect(analysisCellText('', namedCol, EN, {})).toBe('Unassigned');
    expect(analysisCellText('', namedCol, ZH, {})).toBe('Unassigned');
  });
});
