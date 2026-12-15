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
  AggregationDatePart,
  AggregationDateUnit,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DateDiffUnit,
  FilterOperator,
  QueryValueKind,
  QueryValueTypes,
  type AnalysisDescriptor,
  type DatasetAccessDescriptor,
  type EnumValueDescriptor,
  type FieldAggregateDescriptor,
  type FieldDescriptor,
  type LimitsDescriptor,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import type { RecordData } from '@ahoo-wang/wow-view-engine';

/** Fixed retail business clock (2026-09-27 10:00 Beijing time). */
export const INSIGHTS_NOW = new Date('2026-09-27T02:00:00Z');

/** Canonical identifiers for the four retail insight datasets. */
export const RETAIL_DATASET_IDS = {
  SALES_PANORAMA: 'retail.sales_panorama',
  REFUND_ATTRIBUTION: 'retail.refund_attribution',
  MEMBER_RETENTION: 'retail.member_retention',
  LIVE_ORDER_LEDGER: 'retail.live_order_ledger',
} as const;

export type RetailDatasetId =
  (typeof RETAIL_DATASET_IDS)[keyof typeof RETAIL_DATASET_IDS];

/** Plain-language catalog metadata + descriptor + seed rows for one dataset. */
export interface RetailDatasetSeed {
  readonly context: string;
  readonly dataset: string;
  readonly title: string;
  readonly description: string;
  readonly tags: readonly string[];
  readonly version: string;
  readonly updatedLabel: string;
  readonly scopeSummary: string;
  readonly metricGlossary: readonly string[];
  readonly descriptor: QueryModelDescriptor;
  readonly rows: readonly RecordData[];
}

export const STRING_OPS: readonly FilterOperator[] = [
  FilterOperator.EQ,
  FilterOperator.NE,
  FilterOperator.IN,
  FilterOperator.NOT_IN,
  FilterOperator.CONTAINS,
  FilterOperator.STARTS_WITH,
  FilterOperator.IS_NULL,
  FilterOperator.IS_NOT_NULL,
];

export const ENUM_OPS: readonly FilterOperator[] = [
  FilterOperator.EQ,
  FilterOperator.NE,
  FilterOperator.IN,
  FilterOperator.NOT_IN,
  FilterOperator.IS_NULL,
  FilterOperator.IS_NOT_NULL,
];

export const NUM_OPS: readonly FilterOperator[] = [
  FilterOperator.EQ,
  FilterOperator.NE,
  FilterOperator.GT,
  FilterOperator.GTE,
  FilterOperator.LT,
  FilterOperator.LTE,
  FilterOperator.BETWEEN,
  FilterOperator.IS_NULL,
  FilterOperator.IS_NOT_NULL,
];

export const DATE_OPS: readonly FilterOperator[] = [
  FilterOperator.EQ,
  FilterOperator.NE,
  FilterOperator.GT,
  FilterOperator.GTE,
  FilterOperator.LT,
  FilterOperator.LTE,
  FilterOperator.BETWEEN,
  FilterOperator.IS_NULL,
  FilterOperator.IS_NOT_NULL,
];

export const DISPLAY_ONLY_OPS: readonly FilterOperator[] = [
  FilterOperator.EQ,
  FilterOperator.CONTAINS,
  FilterOperator.IS_NULL,
  FilterOperator.IS_NOT_NULL,
];

const NUMERIC_FNS: readonly AggregationFunction[] = [
  AggregationFunction.SUM,
  AggregationFunction.AVG,
  AggregationFunction.MIN,
  AggregationFunction.MAX,
];

export const LIMITS: LimitsDescriptor = {
  maxListSize: 1000,
  defaultListSize: 20,
  maxPageSize: 100,
  maxPageWindow: 10_000,
  maxFilterNodes: 128,
  maxFilterValues: 500,
  maxSortFields: 6,
  aggregation: {
    maxGroups: 6,
    maxMetrics: 12,
    maxElements: 0,
    maxLimit: 500,
    maxExpressionDepth: 6,
    maxExpressionNodes: 32,
  },
};

export function analysisDescriptor(
  firstLastOrderBy: string,
): AnalysisDescriptor {
  return {
    metrics: [
      AggregationMetricType.COUNT,
      AggregationMetricType.NUMERIC,
      AggregationMetricType.ANY,
      AggregationMetricType.FIRST,
      AggregationMetricType.LAST,
      AggregationMetricType.DISTINCT_COUNT,
      AggregationMetricType.DERIVED,
    ],
    approximate: [],
    expressions: true,
    having: {
      metrics: [
        AggregationMetricType.COUNT,
        AggregationMetricType.NUMERIC,
        AggregationMetricType.DISTINCT_COUNT,
        AggregationMetricType.DERIVED,
      ],
    },
    sort: { groups: true, metrics: true },
    dense: true,
    dateUnits: [
      AggregationDateUnit.YEAR,
      AggregationDateUnit.MONTH,
      AggregationDateUnit.WEEK,
      AggregationDateUnit.DAY,
    ],
    dateParts: [
      AggregationDatePart.DAY_OF_WEEK,
      AggregationDatePart.DAY_OF_MONTH,
      AggregationDatePart.MONTH_OF_YEAR,
    ],
    dateDiffUnits: [DateDiffUnit.DAY, DateDiffUnit.HOUR],
    firstLastOrderBy,
  };
}

export function termsAgg(distinct = true): FieldAggregateDescriptor {
  return {
    groups: [AggregationGroupType.TERMS],
    missingKey: true,
    functions: [],
    distinctCount: distinct,
    percentile: false,
    any: true,
    firstLast: true,
    expressionInput: false,
    inMetricFilter: true,
  };
}

export function dateAgg(): FieldAggregateDescriptor {
  return {
    groups: [AggregationGroupType.DATE_HISTOGRAM],
    missingKey: false,
    functions: [AggregationFunction.MIN, AggregationFunction.MAX],
    distinctCount: false,
    percentile: false,
    any: true,
    firstLast: true,
    expressionInput: true,
    inMetricFilter: true,
  };
}

export function numericAgg(): FieldAggregateDescriptor {
  return {
    groups: [AggregationGroupType.HISTOGRAM],
    missingKey: false,
    functions: [...NUMERIC_FNS],
    distinctCount: false,
    percentile: false,
    any: true,
    firstLast: true,
    expressionInput: true,
    inMetricFilter: true,
  };
}

export function enums(
  values: readonly (readonly [string, string])[],
): EnumValueDescriptor[] {
  return values.map(([value, description]) => ({ value, description }));
}

export interface RetailFieldExtra extends Omit<
  Partial<FieldDescriptor>,
  'filter' | 'sort' | 'enum'
> {
  readonly operators?: readonly FilterOperator[];
  readonly sortable?: boolean;
  readonly enumValues?: readonly EnumValueDescriptor[];
}

export function field(
  path: string,
  title: string,
  extra: RetailFieldExtra = {},
): FieldDescriptor {
  const {
    operators = STRING_OPS,
    sortable = true,
    enumValues,
    ...rest
  } = extra;
  return {
    path,
    title,
    description: title,
    kind: QueryValueKind.SCALAR,
    types: [QueryValueTypes.STRING],
    nullable: false,
    project: true,
    filter: { operators: [...operators] },
    sort: { paged: sortable, cursor: sortable },
    ...(enumValues ? { enum: [...enumValues] } : {}),
    aliases: [],
    ...rest,
  };
}

export const CHANNEL_ENUMS = enums([
  ['小程序', '小程序'],
  ['天猫旗舰店', '天猫旗舰店'],
  ['抖音直播', '抖音直播'],
  ['线下门店', '线下门店'],
]);

export const REGION_ENUMS = enums([
  ['华东', '华东大区'],
  ['华南', '华南大区'],
  ['华北', '华北大区'],
  ['西南', '西南大区'],
]);

export const CATEGORY_ENUMS = enums([
  ['卫浴织物', '卫浴织物'],
  ['床品家纺', '床品家纺'],
  ['餐厨收纳', '餐厨收纳'],
]);

export const ORDER_STATUS_ENUMS = enums([
  ['待发货', '待发货'],
  ['已发货', '已发货'],
  ['已完成', '已完成'],
  ['已取消', '已取消'],
]);

export const REFUND_REASON_ENUMS = enums([
  ['尺码不符', '尺码不符'],
  ['色差或手感差异', '色差或手感差异'],
  ['物流破损', '物流破损'],
  ['拍错重拍', '拍错重拍'],
]);

export const REFUND_STATUS_ENUMS = enums([
  ['处理中', '处理中'],
  ['已退款', '已退款'],
  ['已驳回', '已驳回'],
]);

export const TIER_ENUMS = enums([
  ['黑金会员', '黑金会员'],
  ['黄金会员', '黄金会员'],
  ['普通会员', '普通会员'],
]);

/** Scoped access metadata used in Scenario 4 (governance boundaries). */
export const SCOPED_SALES_ACCESS: DatasetAccessDescriptor = {
  scoped: true,
  maskedColumns: ['customer_phone'],
  joinMasks: [
    {
      source: 'customer_profile',
      columns: ['customer_phone'],
      mode: 'mask-columns',
    },
  ],
};
