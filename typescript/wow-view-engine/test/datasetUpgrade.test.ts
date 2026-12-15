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
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  QueryFieldRoles,
  QueryModels,
  QuerySemanticTypes,
  QueryValueTypes,
  SensitivityLevel,
  TimeUnit,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  defineDataset,
  synthesizeDefaultDatasetViews,
  validateDefinition,
} from '../src/index.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

function wideDescriptor(
  overrides: Partial<QueryModelDescriptor> = {},
): QueryModelDescriptor {
  const base = ordersDescriptor();
  return {
    ...base,
    model: QueryModels.DATASET,
    version: 'sha256:retail-wide-v1',
    record: { ...base.record, identity: 'order_id', rootOperators: [] },
    fields: [
      describedField('order_id', {
        title: 'Order ID',
        role: QueryFieldRoles.IDENTITY,
        group: 'Order',
        semantic: {
          type: QuerySemanticTypes.REFERENCE,
          contextName: 'order',
          aggregateName: 'order',
          tenantField: 'tenant_id',
        },
      }),
      describedField('tenant_id', {
        role: QueryFieldRoles.TENANT_ID,
      }),
      describedField('customer_id', {
        title: 'Customer',
        group: 'Customer',
        semantic: {
          type: QuerySemanticTypes.REFERENCE,
          contextName: 'crm',
          aggregateName: 'customer',
        },
      }),
      describedField('channel', {
        title: 'Channel',
        group: 'Order',
      }),
      describedField('gmv', {
        title: 'GMV',
        group: 'Finance',
        types: [QueryValueTypes.DECIMAL],
        exactNumber: true,
        semantic: {
          type: QuerySemanticTypes.MONEY,
          scale: 2,
          currency: 'CNY',
        },
      }),
      describedField('discount_rate', {
        title: 'Discount Rate',
        group: 'Finance',
        types: [QueryValueTypes.DECIMAL],
        semantic: {
          type: QuerySemanticTypes.DECIMAL,
          scale: 4,
        },
      }),
      describedField('fulfill_duration', {
        title: 'Fulfillment Time',
        group: 'Logistics',
        types: [QueryValueTypes.INTEGER],
        semantic: {
          type: QuerySemanticTypes.DURATION,
          timeUnit: TimeUnit.SECONDS,
        },
      }),
      describedField('order_time', {
        title: 'Order Time',
        role: QueryFieldRoles.EVENT_TIME,
        group: 'Order',
        types: [QueryValueTypes.INTEGER],
        semantic: { type: QuerySemanticTypes.TEMPORAL_EPOCH },
        aggregate: {
          groups: [
            AggregationGroupType.DATE_HISTOGRAM,
            AggregationGroupType.DATE_PART,
          ],
          missingKey: false,
          functions: [AggregationFunction.MIN, AggregationFunction.MAX],
          distinctCount: false,
          percentile: false,
          any: false,
          firstLast: true,
          expressionInput: false,
          inMetricFilter: true,
        },
      }),
      describedField('phone_masked', {
        title: 'Phone',
        group: 'Customer',
        sensitivity: {
          level: SensitivityLevel.DISPLAY,
          comparable: true,
          aggregatable: false,
          mask: 'redact',
        },
      }),
      describedField('tier_masked', {
        title: 'VIP Tier',
        group: 'Customer',
        sensitivity: {
          level: SensitivityLevel.DISPLAY,
          comparable: true,
          aggregatable: true,
          mask: 'partial',
        },
      }),
    ],
    elements: [],
    metrics: [
      {
        name: 'total_gmv',
        title: 'Total GMV',
        description: 'Sum of order GMV',
        metric: {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: { type: AggregationExpressionType.FIELD, field: 'gmv' },
          alias: 'total_gmv',
        },
        semantic: {
          type: QuerySemanticTypes.MONEY,
          scale: 2,
          currency: 'CNY',
        },
        group: 'Finance',
      },
    ],
    access: {
      scoped: true,
      maskedColumns: ['phone_masked'],
      joinMasks: [
        {
          source: 'customer',
          columns: ['phone_masked'],
          mode: 'mask-columns',
        },
      ],
    },
    ...overrides,
  };
}

describe('defineDataset first-class upgrade (D623/D624)', () => {
  it('auto-derives timeField from role=event-time, falling back to first temporal DATE_HISTOGRAM field', () => {
    const withEventTime = defineDataset(wideDescriptor(), {
      id: 'retail.order_wide',
      source: 'retail.order_wide',
      title: 'Order Wide',
    });
    expect(withEventTime.timeField).toBe('order_time');

    const fallbackDescriptor = wideDescriptor({
      fields: [
        describedField('order_id'),
        describedField('created_date', {
          semantic: { type: QuerySemanticTypes.TEMPORAL_DATE },
          aggregate: {
            groups: [AggregationGroupType.DATE_HISTOGRAM],
            missingKey: false,
            functions: [AggregationFunction.MIN, AggregationFunction.MAX],
            distinctCount: false,
            percentile: false,
            any: false,
            firstLast: false,
            expressionInput: false,
            inMetricFilter: true,
          },
        }),
      ],
    });
    const withFallback = defineDataset(fallbackDescriptor, {
      id: 'retail.fallback',
      source: 'retail.fallback',
      title: 'Fallback',
    });
    expect(withFallback.timeField).toBe('created_date');
  });

  it('passes through REFERENCE (with tenantField), MONEY, DECIMAL, DURATION, exactNumber, sensitivity, group -> fieldGroups, top-level metrics and access', () => {
    const def = defineDataset(wideDescriptor(), {
      id: 'retail.order_wide',
      source: 'retail.order_wide',
      title: 'Order Wide',
    });

    const field = (name: string) => def.fields.find(f => f.name === name);
    expect(field('order_id')?.reference).toEqual({
      contextName: 'order',
      aggregateName: 'order',
      tenantField: 'tenant_id',
    });
    expect(field('customer_id')?.reference).toEqual({
      contextName: 'crm',
      aggregateName: 'customer',
    });
    expect(field('gmv')?.numeric).toEqual({
      type: 'money',
      scale: 2,
      currency: 'CNY',
    });
    expect(field('gmv')?.exactNumbers).toBe('decimal');
    expect(field('discount_rate')?.numeric).toEqual({
      type: 'decimal',
      scale: 4,
    });
    expect(field('fulfill_duration')?.duration).toEqual({
      timeUnit: TimeUnit.SECONDS,
    });
    expect(field('phone_masked')?.sensitivity).toEqual({
      level: SensitivityLevel.DISPLAY,
      comparable: true,
      aggregatable: false,
      mask: 'redact',
    });
    expect(field('tier_masked')?.sensitivity).toEqual({
      level: SensitivityLevel.DISPLAY,
      comparable: true,
      aggregatable: true,
      mask: 'partial',
    });

    // aggregatable: false stays excluded from analysis; aggregatable: true is admitted
    const aggFields = def.analysis?.fields.map(f => f.field) ?? [];
    expect(aggFields).not.toContain('phone_masked');
    expect(aggFields).toContain('tier_masked');

    // Auto-derived fieldGroups preserve descriptor group order without duplicates
    expect(def.fieldGroups).toEqual([
      {
        id: 'Order',
        label: 'Order',
        fields: ['order_id', 'channel', 'order_time'],
      },
      {
        id: 'Customer',
        label: 'Customer',
        fields: ['customer_id', 'phone_masked', 'tier_masked'],
      },
      { id: 'Finance', label: 'Finance', fields: ['gmv', 'discount_rate'] },
      { id: 'Logistics', label: 'Logistics', fields: ['fulfill_duration'] },
    ]);

    // Top-level descriptor.metrics and descriptor.access are preserved cleanly
    expect(def.metrics).toHaveLength(1);
    expect(def.metrics?.[0]?.name).toBe('total_gmv');
    expect(def.access).toEqual({
      scoped: true,
      maskedColumns: ['phone_masked'],
      joinMasks: [
        { source: 'customer', columns: ['phone_masked'], mode: 'mask-columns' },
      ],
    });

    // Definition passes validation cleanly with zero errors
    const errors = validateDefinition(def, builtinFieldKindRegistry).filter(
      found => found.severity === 'error',
    );
    expect(errors).toEqual([]);
  });

  it('deterministically synthesizes default trend overview and detail table views folding system technical columns', () => {
    const desc = wideDescriptor();
    const views = synthesizeDefaultDatasetViews(desc);
    expect(views).toHaveLength(2);

    const [detail, overview] = views;
    expect(detail?.id).toBe('detail');
    expect(overview?.id).toBe('overview');
    expect(overview?.config.kind).toBe('analysis');
    if (overview?.config.kind === 'analysis') {
      expect(overview.config.groups[0]).toMatchObject({
        type: AggregationGroupType.DATE_HISTOGRAM,
        field: 'order_time',
      });
      // Prefers top-level descriptor.metrics KPI when valid
      expect(overview.config.metrics[0]).toMatchObject({
        type: AggregationMetricType.NUMERIC,
        expression: { field: 'gmv' },
        function: AggregationFunction.SUM,
      });
    }

    expect(detail?.config.kind).toBe('record');
    if (detail?.config.kind === 'record') {
      const visibleNames = detail.config.table.columns
        .filter(column => column.hidden !== true)
        .map(column => column.field);
      const hiddenNames = detail.config.table.columns
        .filter(column => column.hidden === true)
        .map(column => column.field);
      // Business columns visible; system technical column tenant_id folded
      expect(visibleNames).toContain('channel');
      expect(visibleNames).toContain('gmv');
      expect(hiddenNames).toContain('tenant_id');
    }

    // defineDataset attaches synthesized default views automatically when spec.views is omitted
    const def = defineDataset(desc, {
      id: 'retail.order_wide',
      source: 'retail.order_wide',
      title: 'Order Wide',
    });
    expect(def.views).toHaveLength(2);
    expect(
      validateDefinition(def, builtinFieldKindRegistry).filter(
        found => found.severity === 'error',
      ),
    ).toEqual([]);
  });

  it('falls back to categorical TERMS bar overview, DISTINCT_COUNT / COUNT semantic metrics, and numeric SUM / COUNT fallback metrics', () => {
    const base = ordersDescriptor();
    // Descriptor without time field, with COUNT and DISTINCT_COUNT semantic metrics
    const categorical: QueryModelDescriptor = {
      ...base,
      model: QueryModels.DATASET,
      record: { ...base.record, identity: 'id', rootOperators: [] },
      fields: [
        describedField('id', { role: QueryFieldRoles.IDENTITY }),
        describedField('region', {
          title: 'Region',
          aggregate: {
            groups: [AggregationGroupType.TERMS],
            missingKey: false,
            functions: [],
            distinctCount: true,
            percentile: false,
            any: false,
            firstLast: false,
            expressionInput: false,
            inMetricFilter: true,
          },
        }),
        describedField('revenue', {
          title: 'Revenue',
          types: [QueryValueTypes.DECIMAL],
          semantic: { type: QuerySemanticTypes.DECIMAL, scale: 2 },
          aggregate: {
            groups: [],
            missingKey: false,
            functions: [AggregationFunction.SUM],
            distinctCount: false,
            percentile: false,
            any: false,
            firstLast: false,
            expressionInput: true,
            inMetricFilter: true,
          },
        }),
      ],
      elements: [],
      metrics: [
        {
          name: 'unique_regions',
          title: 'Unique Regions',
          metric: {
            type: AggregationMetricType.DISTINCT_COUNT,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'region',
            },
            alias: 'unique_regions',
          },
        },
      ],
    };

    const views1 = synthesizeDefaultDatasetViews(categorical);
    const overview1 = views1.find(v => v.id === 'overview');
    expect(overview1?.config.kind).toBe('analysis');
    if (overview1?.config.kind === 'analysis') {
      expect(overview1.config.chart.type).toBe('bar');
      expect(overview1.config.groups[0]).toMatchObject({
        type: AggregationGroupType.TERMS,
        field: 'region',
      });
      expect(overview1.config.metrics[0]).toMatchObject({
        type: AggregationMetricType.DISTINCT_COUNT,
        expression: { field: 'region' },
      });
    }

    // COUNT semantic metric
    const withCountMetric: QueryModelDescriptor = {
      ...categorical,
      metrics: [
        {
          name: 'total_rows',
          title: 'Total Rows',
          metric: { type: AggregationMetricType.COUNT, alias: 'total_rows' },
        },
      ],
    };
    const views2 = synthesizeDefaultDatasetViews(withCountMetric);
    const overview2 = views2.find(v => v.id === 'overview');
    if (overview2?.config.kind === 'analysis') {
      expect(overview2.config.metrics[0]).toMatchObject({
        type: AggregationMetricType.COUNT,
      });
    }

    // No semantic metrics -> falls back to SUM of first numeric field
    const withoutMetrics: QueryModelDescriptor = {
      ...categorical,
      metrics: undefined,
    };
    const views3 = synthesizeDefaultDatasetViews(withoutMetrics);
    const overview3 = views3.find(v => v.id === 'overview');
    if (overview3?.config.kind === 'analysis') {
      expect(overview3.config.metrics[0]).toMatchObject({
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.SUM,
        expression: { field: 'revenue' },
      });
    }

    // No numeric fields and no groupable fields -> ungrouped metric card with COUNT
    const countOnly: QueryModelDescriptor = {
      ...base,
      model: QueryModels.DATASET,
      record: { ...base.record, identity: 'id', rootOperators: [] },
      fields: [
        describedField('id', {
          role: QueryFieldRoles.IDENTITY,
          aggregate: undefined,
        }),
      ],
      elements: [],
      metrics: undefined,
    };
    const views4 = synthesizeDefaultDatasetViews(countOnly);
    const overview4 = views4.find(v => v.id === 'overview');
    if (overview4?.config.kind === 'analysis') {
      expect(overview4.config.groups).toEqual([]);
      expect(overview4.config.chart.type).toBe('metric');
      expect(overview4.config.metrics[0]).toMatchObject({
        type: AggregationMetricType.COUNT,
      });
    }
  });
});
