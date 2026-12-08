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
  PagingMode,
  QueryFieldRoles,
  QueryModels,
  QuerySemanticTypes,
  QueryValueKind,
  QueryValueTypes,
  SensitivityLevel,
  type AnalysisDescriptor,
  type EnumValueDescriptor,
  type FieldAggregateDescriptor,
  type FieldDescriptor,
  type LimitsDescriptor,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import type { RecordData } from '@ahoo-wang/wow-view-engine';

/** Fixed clock for deterministic dataset stories and tests. */
export const DATASET_NOW = new Date('2026-09-27T08:00:00Z');

/** Canonical `{context}.{dataset}` identifiers of the demo datasets. */
export const DATASET_IDS = {
  SALES: 'ordering.sales',
  SHIPMENTS: 'fulfillment.shipments',
  SETTLEMENTS: 'finance.settlements',
  CAMPAIGNS: 'marketing.campaigns',
} as const;

export type DatasetId = (typeof DATASET_IDS)[keyof typeof DATASET_IDS];

/** A dataset's directory metadata, capability descriptor, and in-memory rows. */
export interface DatasetSeed {
  readonly context: string;
  readonly dataset: string;
  readonly title: string;
  readonly descriptor: QueryModelDescriptor;
  readonly rows: readonly RecordData[];
}

const STRING_OPERATORS: readonly FilterOperator[] = [
  FilterOperator.EQ,
  FilterOperator.NE,
  FilterOperator.IN,
  FilterOperator.NOT_IN,
  FilterOperator.CONTAINS,
  FilterOperator.STARTS_WITH,
  FilterOperator.ENDS_WITH,
  FilterOperator.IS_NULL,
  FilterOperator.IS_NOT_NULL,
  FilterOperator.IS_EMPTY_STRING,
  FilterOperator.IS_NOT_EMPTY_STRING,
];

const ENUM_OPERATORS: readonly FilterOperator[] = [
  FilterOperator.EQ,
  FilterOperator.NE,
  FilterOperator.IN,
  FilterOperator.NOT_IN,
  FilterOperator.IS_NULL,
  FilterOperator.IS_NOT_NULL,
];

const NUMBER_OPERATORS: readonly FilterOperator[] = [
  FilterOperator.EQ,
  FilterOperator.NE,
  FilterOperator.GT,
  FilterOperator.GTE,
  FilterOperator.LT,
  FilterOperator.LTE,
  FilterOperator.BETWEEN,
  FilterOperator.IN,
  FilterOperator.NOT_IN,
  FilterOperator.IS_NULL,
  FilterOperator.IS_NOT_NULL,
];

const DATE_OPERATORS: readonly FilterOperator[] = [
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

const DISPLAY_SENSITIVE_OPERATORS: readonly FilterOperator[] = [
  FilterOperator.EQ,
  FilterOperator.NE,
  FilterOperator.CONTAINS,
  FilterOperator.STARTS_WITH,
  FilterOperator.ENDS_WITH,
  FilterOperator.IS_NULL,
  FilterOperator.IS_NOT_NULL,
];

const NUMERIC_FUNCTIONS: readonly AggregationFunction[] = [
  AggregationFunction.SUM,
  AggregationFunction.AVG,
  AggregationFunction.MIN,
  AggregationFunction.MAX,
  AggregationFunction.STDDEV,
  AggregationFunction.VARIANCE,
];

const DEFAULT_LIMITS: LimitsDescriptor = {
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

/**
 * Shared analysis capabilities of the demo dataset backend.
 *
 * Intentionally omits `windows` (not evaluated by `memorySource`) and
 * calendar filter operators (`TODAY`, etc.) so every offered query runs
 * faithfully in-browser and in Node tests.
 */
function datasetAnalysis(firstLastOrderBy: string): AnalysisDescriptor {
  return {
    metrics: [
      AggregationMetricType.COUNT,
      AggregationMetricType.NUMERIC,
      AggregationMetricType.ANY,
      AggregationMetricType.FIRST,
      AggregationMetricType.LAST,
      AggregationMetricType.DISTINCT_COUNT,
      AggregationMetricType.PERCENTILE,
      AggregationMetricType.DERIVED,
    ],
    approximate: [AggregationMetricType.PERCENTILE],
    expressions: true,
    having: {
      metrics: [
        AggregationMetricType.COUNT,
        AggregationMetricType.NUMERIC,
        AggregationMetricType.DISTINCT_COUNT,
        AggregationMetricType.PERCENTILE,
        AggregationMetricType.DERIVED,
      ],
    },
    sort: { groups: true, metrics: true },
    dense: true,
    dateUnits: [
      AggregationDateUnit.YEAR,
      AggregationDateUnit.QUARTER,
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

function stringField(
  path: string,
  description: string,
  options: {
    role?: FieldDescriptor['role'];
    nullable?: boolean;
    sortable?: boolean;
    aggregate?: FieldAggregateDescriptor;
  } = {},
): FieldDescriptor {
  const sortable = options.sortable ?? true;
  return {
    path,
    ...(options.role === undefined ? {} : { role: options.role }),
    types: [QueryValueTypes.STRING],
    kind: QueryValueKind.SCALAR,
    nullable: options.nullable ?? false,
    description,
    project: true,
    filter: { operators: [...STRING_OPERATORS] },
    sort: { paged: sortable, cursor: sortable },
    ...(options.aggregate === undefined
      ? {
          aggregate: {
            groups: [AggregationGroupType.TERMS],
            missingKey: true,
            functions: [],
            distinctCount: true,
            percentile: false,
            any: true,
            firstLast: true,
            expressionInput: false,
            inMetricFilter: true,
          },
        }
      : { aggregate: options.aggregate }),
    aliases: [],
  };
}

function enumField(
  path: string,
  description: string,
  values: readonly EnumValueDescriptor[],
): FieldDescriptor {
  return {
    path,
    types: [QueryValueTypes.STRING],
    kind: QueryValueKind.SCALAR,
    nullable: false,
    description,
    enum: [...values],
    project: true,
    filter: { operators: [...ENUM_OPERATORS] },
    sort: { paged: true, cursor: true },
    aggregate: {
      groups: [AggregationGroupType.TERMS],
      missingKey: true,
      functions: [],
      distinctCount: true,
      percentile: false,
      any: true,
      firstLast: true,
      expressionInput: false,
      inMetricFilter: true,
    },
    aliases: [],
  };
}

function dateField(
  path: string,
  description: string,
  role?: FieldDescriptor['role'],
): FieldDescriptor {
  return {
    path,
    ...(role === undefined ? {} : { role }),
    types: [QueryValueTypes.STRING],
    kind: QueryValueKind.SCALAR,
    nullable: false,
    semantic: { type: QuerySemanticTypes.TEMPORAL_DATE },
    description,
    project: true,
    filter: { operators: [...DATE_OPERATORS] },
    sort: { paged: true, cursor: true },
    aggregate: {
      groups: [
        AggregationGroupType.DATE_HISTOGRAM,
        AggregationGroupType.DATE_PART,
      ],
      missingKey: false,
      functions: [AggregationFunction.MIN, AggregationFunction.MAX],
      distinctCount: true,
      percentile: false,
      any: true,
      firstLast: true,
      expressionInput: false,
      inMetricFilter: true,
    },
    aliases: [],
  };
}

function moneyField(path: string, description: string): FieldDescriptor {
  return {
    path,
    types: [QueryValueTypes.DECIMAL],
    kind: QueryValueKind.SCALAR,
    nullable: false,
    semantic: {
      type: QuerySemanticTypes.MONEY,
      scale: 2,
      currency: 'CNY',
    },
    description,
    project: true,
    filter: { operators: [...NUMBER_OPERATORS] },
    sort: { paged: true, cursor: true },
    aggregate: {
      groups: [AggregationGroupType.HISTOGRAM],
      missingKey: false,
      functions: [...NUMERIC_FUNCTIONS],
      distinctCount: true,
      percentile: true,
      any: true,
      firstLast: true,
      expressionInput: true,
      inMetricFilter: true,
    },
    aliases: [],
  };
}

function integerField(path: string, description: string): FieldDescriptor {
  return {
    path,
    types: [QueryValueTypes.INTEGER],
    kind: QueryValueKind.SCALAR,
    nullable: false,
    description,
    project: true,
    filter: { operators: [...NUMBER_OPERATORS] },
    sort: { paged: true, cursor: true },
    aggregate: {
      groups: [AggregationGroupType.HISTOGRAM, AggregationGroupType.TERMS],
      missingKey: false,
      functions: [...NUMERIC_FUNCTIONS],
      distinctCount: true,
      percentile: true,
      any: true,
      firstLast: true,
      expressionInput: true,
      inMetricFilter: true,
    },
    aliases: [],
  };
}

function displaySensitiveField(
  path: string,
  description: string,
): FieldDescriptor {
  return {
    path,
    types: [QueryValueTypes.STRING],
    kind: QueryValueKind.SCALAR,
    nullable: false,
    description,
    sensitivity: {
      level: SensitivityLevel.DISPLAY,
      comparable: true,
    },
    project: true,
    filter: { operators: [...DISPLAY_SENSITIVE_OPERATORS] },
    sort: { paged: true, cursor: false },
    aliases: [],
  };
}

function confidentialField(path: string, description: string): FieldDescriptor {
  return {
    path,
    types: [QueryValueTypes.STRING],
    kind: QueryValueKind.SCALAR,
    nullable: false,
    description,
    sensitivity: {
      level: SensitivityLevel.CONFIDENTIAL,
      comparable: false,
    },
    project: true,
    filter: { operators: [] },
    sort: { paged: false, cursor: false },
    aliases: [],
  };
}

/** Deterministic ISO calendar date (`YYYY-MM-DD`) ending near `2026-09-26`. */
function isoDate(daysBeforeEnd: number): string {
  const end = Date.UTC(2026, 8, 26);
  const value = new Date(end - daysBeforeEnd * 86_400_000);
  const year = value.getUTCFullYear();
  const month = String(value.getUTCMonth() + 1).padStart(2, '0');
  const day = String(value.getUTCDate()).padStart(2, '0');
  return `${year}-${month}-${day}`;
}

const TENANT_ID = 'tenant-qimu';

const SALES_REGIONS: readonly EnumValueDescriptor[] = [
  { value: '华东', description: '华东大区' },
  { value: '华北', description: '华北大区' },
  { value: '华南', description: '华南大区' },
  { value: '西南', description: '西南大区' },
];

const SALES_CHANNELS: readonly EnumValueDescriptor[] = [
  { value: '小程序', description: '微信小程序' },
  { value: '天猫旗舰', description: '天猫官方旗舰店' },
  { value: '线下门店', description: '品牌直营门店' },
  { value: '企业采购', description: '大客户企业采买' },
];

const SALES_STATUSES: readonly EnumValueDescriptor[] = [
  { value: 'PAID', description: '已支付' },
  { value: 'SHIPPED', description: '已发货' },
  { value: 'COMPLETED', description: '已完成' },
  { value: 'CANCELLED', description: '已取消' },
];

const SHIPMENT_CARRIERS: readonly EnumValueDescriptor[] = [
  { value: '顺丰速运', description: '顺丰速运' },
  { value: '京东物流', description: '京东物流' },
  { value: '中通快递', description: '中通快递' },
  { value: '德邦快递', description: '德邦快递' },
];

const SHIPMENT_WAREHOUSES: readonly EnumValueDescriptor[] = [
  { value: '上海青浦仓', description: '上海青浦仓' },
  { value: '北京顺义仓', description: '北京顺义仓' },
  { value: '广州黄埔仓', description: '广州黄埔仓' },
  { value: '成都双流仓', description: '成都双流仓' },
];

const SHIPMENT_STATUSES: readonly EnumValueDescriptor[] = [
  { value: 'DISPATCHED', description: '已出库' },
  { value: 'IN_TRANSIT', description: '运输中' },
  { value: 'DELIVERED', description: '已签收' },
  { value: 'DELAYED', description: '时效异常' },
];

const MERCHANT_TIERS: readonly EnumValueDescriptor[] = [
  { value: '核心大客', description: '核心大客' },
  { value: '品牌直营', description: '品牌直营' },
  { value: '区域代理', description: '区域代理' },
];

const PAY_CHANNELS: readonly EnumValueDescriptor[] = [
  { value: '微信支付', description: '微信支付' },
  { value: '支付宝', description: '支付宝' },
  { value: '对公转账', description: '对公转账' },
];

const SETTLEMENT_STATUSES: readonly EnumValueDescriptor[] = [
  { value: 'SETTLED', description: '已打款' },
  { value: 'PENDING', description: '待打款' },
  { value: 'RECONCILING', description: '对账中' },
];

const CAMPAIGN_CHANNELS: readonly EnumValueDescriptor[] = [
  { value: '站内弹窗', description: '站内弹窗' },
  { value: '社群私域', description: '社群私域' },
  { value: '短视频投放', description: '短视频投放' },
  { value: '搜索广告', description: '搜索广告' },
];

const CAMPAIGN_STATUSES: readonly EnumValueDescriptor[] = [
  { value: 'ACTIVE', description: '投放中' },
  { value: 'PAUSED', description: '已暂停' },
  { value: 'ENDED', description: '已结束' },
];

const SALES_ROWS: readonly RecordData[] = Array.from(
  { length: 36 },
  (_, index) => {
    const regions = ['华东', '华北', '华南', '西南'];
    const channels = ['小程序', '天猫旗舰', '线下门店', '企业采购'];
    const statuses = ['COMPLETED', 'COMPLETED', 'SHIPPED', 'PAID', 'CANCELLED'];
    const region = regions[index % regions.length];
    const channel = channels[(index * 3 + Math.floor(index / 4)) % 4];
    const status = statuses[(index * 2 + (index % 3)) % statuses.length];
    const base =
      channel === '企业采购'
        ? 4200
        : channel === '线下门店'
          ? 1480
          : channel === '天猫旗舰'
            ? 860
            : 520;
    const regionBoost =
      region === '华东'
        ? 1.25
        : region === '华北'
          ? 1.1
          : region === '华南'
            ? 1.0
            : 0.85;
    const amount = Number(
      ((base + ((index * 173) % 690)) * regionBoost).toFixed(2),
    );
    const suffix = String(1000 + ((index * 37 + 19) % 8999));
    return {
      id: `sale-${String(index + 1).padStart(4, '0')}`,
      tenant_id: TENANT_ID,
      order_no: `SO-202609-${String(1001 + index)}`,
      region,
      channel,
      status,
      order_date: isoDate(index * 2),
      amount,
      customer_phone: `13${(index % 7) + 3}****${suffix}`,
      cost_secret: '***',
    };
  },
);

const SHIPMENT_ROWS: readonly RecordData[] = Array.from(
  { length: 30 },
  (_, index) => {
    const carriers = ['顺丰速运', '京东物流', '中通快递', '德邦快递'];
    const warehouses = ['上海青浦仓', '北京顺义仓', '广州黄埔仓', '成都双流仓'];
    const statuses = [
      'DELIVERED',
      'DELIVERED',
      'IN_TRANSIT',
      'DISPATCHED',
      'DELAYED',
    ];
    const carrier = carriers[index % carriers.length];
    const warehouse = warehouses[(index + Math.floor(index / 3)) % 4];
    const status = statuses[(index * 3 + 1) % statuses.length];
    const baseHours =
      carrier === '顺丰速运'
        ? 22
        : carrier === '京东物流'
          ? 28
          : carrier === '德邦快递'
            ? 42
            : 48;
    const transit_hours =
      baseHours + ((index * 7) % 18) + (status === 'DELAYED' ? 24 : 0);
    const freight_amount = Number(
      (
        (carrier === '顺丰速运'
          ? 26
          : carrier === '京东物流'
            ? 20
            : carrier === '德邦快递'
              ? 34
              : 12) +
        ((index * 11) % 19) * 0.5
      ).toFixed(2),
    );
    return {
      id: `ship-${String(index + 1).padStart(4, '0')}`,
      tenant_id: TENANT_ID,
      shipment_no: `SF-202609-${String(2001 + index)}`,
      carrier,
      warehouse,
      status,
      ship_date: isoDate(index * 2 + 1),
      freight_amount,
      transit_hours,
    };
  },
);

const SETTLEMENT_ROWS: readonly RecordData[] = Array.from(
  { length: 24 },
  (_, index) => {
    const tiers = ['核心大客', '品牌直营', '区域代理'];
    const channels = ['微信支付', '支付宝', '对公转账'];
    const statuses = ['SETTLED', 'SETTLED', 'PENDING', 'RECONCILING'];
    const merchant_tier = tiers[index % tiers.length];
    const pay_channel = channels[(index * 2 + 1) % channels.length];
    const status = statuses[(index + Math.floor(index / 4)) % statuses.length];
    const base =
      merchant_tier === '核心大客'
        ? 18_500
        : merchant_tier === '品牌直营'
          ? 11_200
          : 6_800;
    const settled_amount = Number((base + ((index * 911) % 4800)).toFixed(2));
    const rate =
      pay_channel === '对公转账'
        ? 0.0015
        : pay_channel === '微信支付'
          ? 0.006
          : 0.0055;
    const fee_amount = Number((settled_amount * rate).toFixed(2));
    return {
      id: `stl-${String(index + 1).padStart(4, '0')}`,
      tenant_id: TENANT_ID,
      settlement_no: `STL-202609-${String(3001 + index)}`,
      merchant_tier,
      pay_channel,
      status,
      settled_date: isoDate(index * 3),
      settled_amount,
      fee_amount,
    };
  },
);

const CAMPAIGN_ROWS: readonly RecordData[] = Array.from(
  { length: 16 },
  (_, index) => {
    const names = [
      '秋装上新满减',
      '会员日双倍积分',
      '企业礼盒专场',
      '直播间限时秒杀',
      '老客回流领券',
      '品类跨店满赠',
      '周末闪购专场',
      '品牌周年庆典',
    ];
    const channels = ['站内弹窗', '社群私域', '短视频投放', '搜索广告'];
    const statuses = ['ACTIVE', 'ACTIVE', 'PAUSED', 'ENDED'];
    const channel = channels[index % channels.length];
    const status = statuses[(index + 1) % statuses.length];
    const spend_amount = Number((2_400 + ((index * 547) % 5_600)).toFixed(2));
    const roi =
      channel === '社群私域'
        ? 4.6
        : channel === '站内弹窗'
          ? 3.8
          : channel === '搜索广告'
            ? 3.1
            : 2.7;
    const attributed_gmv = Number((spend_amount * roi).toFixed(2));
    const conversions = Math.round(attributed_gmv / 240);
    return {
      id: `cmp-${String(index + 1).padStart(4, '0')}`,
      tenant_id: TENANT_ID,
      campaign_code: `CMP-2026-${String(101 + index)}`,
      campaign_name: `${names[index % names.length]} #${Math.floor(index / names.length) + 1}`,
      channel,
      status,
      launch_date: isoDate(index * 4),
      spend_amount,
      attributed_gmv,
      conversions,
    };
  },
);

/**
 * `ordering.sales` (销售订单): inspired by `eshop-ordering.sales.json`.
 *
 * Uses `PagingMode.PAGED`, includes `TEMPORAL_DATE` (`order_date`),
 * `MONEY` (`amount`), `SensitivityLevel.DISPLAY` (`customer_phone`), and
 * `SensitivityLevel.CONFIDENTIAL` (`cost_secret`).
 */
export function salesDatasetSeed(
  version = 'sha256:ordering-sales-v1',
): DatasetSeed {
  return {
    context: 'ordering',
    dataset: 'sales',
    title: '销售订单',
    descriptor: {
      model: QueryModels.DATASET,
      version,
      timeZone: 'Asia/Shanghai',
      record: {
        identity: 'id',
        paging: [PagingMode.LIST, PagingMode.PAGED, PagingMode.CURSOR],
        rootOperators: [],
      },
      limits: DEFAULT_LIMITS,
      analysis: datasetAnalysis('order_date'),
      fields: [
        stringField('id', '记录主键', { role: QueryFieldRoles.IDENTITY }),
        stringField('tenant_id', '租户标识', {
          role: QueryFieldRoles.TENANT_ID,
        }),
        stringField('order_no', '订单编号'),
        enumField('region', '销售区域', SALES_REGIONS),
        enumField('channel', '销售渠道', SALES_CHANNELS),
        enumField('status', '订单状态', SALES_STATUSES),
        dateField('order_date', '下单日期', QueryFieldRoles.EVENT_TIME),
        moneyField('amount', '订单金额'),
        displaySensitiveField('customer_phone', '客户手机号'),
        confidentialField('cost_secret', '采购成本秘钥'),
      ],
      elements: [],
      dynamic: [],
      constraints: [],
    },
    rows: SALES_ROWS,
  };
}

/**
 * `fulfillment.shipments` (履约运单): cursor-only paging (`PagingMode.CURSOR`)
 * so `defineDataset` automatically configures cursor navigation.
 */
export function shipmentsDatasetSeed(
  version = 'sha256:fulfillment-shipments-v1',
): DatasetSeed {
  return {
    context: 'fulfillment',
    dataset: 'shipments',
    title: '履约运单',
    descriptor: {
      model: QueryModels.DATASET,
      version,
      timeZone: 'Asia/Shanghai',
      record: {
        identity: 'id',
        paging: [PagingMode.LIST, PagingMode.CURSOR],
        rootOperators: [],
      },
      limits: DEFAULT_LIMITS,
      analysis: datasetAnalysis('ship_date'),
      fields: [
        stringField('id', '记录主键', { role: QueryFieldRoles.IDENTITY }),
        stringField('tenant_id', '租户标识', {
          role: QueryFieldRoles.TENANT_ID,
        }),
        stringField('shipment_no', '运单编号'),
        enumField('carrier', '承运商', SHIPMENT_CARRIERS),
        enumField('warehouse', '发货仓库', SHIPMENT_WAREHOUSES),
        enumField('status', '履约状态', SHIPMENT_STATUSES),
        dateField('ship_date', '发货日期', QueryFieldRoles.EVENT_TIME),
        moneyField('freight_amount', '运费金额'),
        integerField('transit_hours', '在途时长（小时）'),
      ],
      elements: [],
      dynamic: [],
      constraints: [],
    },
    rows: SHIPMENT_ROWS,
  };
}

/** `finance.settlements` (资金结算): paged dataset with settled amount & fee. */
export function settlementsDatasetSeed(
  version = 'sha256:finance-settlements-v1',
): DatasetSeed {
  return {
    context: 'finance',
    dataset: 'settlements',
    title: '资金结算',
    descriptor: {
      model: QueryModels.DATASET,
      version,
      timeZone: 'Asia/Shanghai',
      record: {
        identity: 'id',
        paging: [PagingMode.LIST, PagingMode.PAGED, PagingMode.CURSOR],
        rootOperators: [],
      },
      limits: DEFAULT_LIMITS,
      analysis: datasetAnalysis('settled_date'),
      fields: [
        stringField('id', '记录主键', { role: QueryFieldRoles.IDENTITY }),
        stringField('tenant_id', '租户标识', {
          role: QueryFieldRoles.TENANT_ID,
        }),
        stringField('settlement_no', '结算单号'),
        enumField('merchant_tier', '商户等级', MERCHANT_TIERS),
        enumField('pay_channel', '支付渠道', PAY_CHANNELS),
        enumField('status', '结算状态', SETTLEMENT_STATUSES),
        dateField('settled_date', '结算日期', QueryFieldRoles.EVENT_TIME),
        moneyField('settled_amount', '结算金额'),
        moneyField('fee_amount', '手续费'),
      ],
      elements: [],
      dynamic: [],
      constraints: [],
    },
    rows: SETTLEMENT_ROWS,
  };
}

/** `marketing.campaigns` (营销活动): dynamic dataset toggled on/off at runtime. */
export function campaignsDatasetSeed(
  version = 'sha256:marketing-campaigns-v1',
): DatasetSeed {
  return {
    context: 'marketing',
    dataset: 'campaigns',
    title: '营销活动',
    descriptor: {
      model: QueryModels.DATASET,
      version,
      timeZone: 'Asia/Shanghai',
      record: {
        identity: 'id',
        paging: [PagingMode.LIST, PagingMode.PAGED, PagingMode.CURSOR],
        rootOperators: [],
      },
      limits: DEFAULT_LIMITS,
      analysis: datasetAnalysis('launch_date'),
      fields: [
        stringField('id', '记录主键', { role: QueryFieldRoles.IDENTITY }),
        stringField('tenant_id', '租户标识', {
          role: QueryFieldRoles.TENANT_ID,
        }),
        stringField('campaign_code', '活动编号'),
        stringField('campaign_name', '活动名称'),
        enumField('channel', '投放渠道', CAMPAIGN_CHANNELS),
        enumField('status', '活动状态', CAMPAIGN_STATUSES),
        dateField('launch_date', '上线日期', QueryFieldRoles.EVENT_TIME),
        moneyField('spend_amount', '投放花费'),
        moneyField('attributed_gmv', '归因 GMV'),
        integerField('conversions', '转化人数'),
      ],
      elements: [],
      dynamic: [],
      constraints: [],
    },
    rows: CAMPAIGN_ROWS,
  };
}

/** The three always-on datasets of the discovery & wording stories. */
export function coreDatasetSeeds(): readonly DatasetSeed[] {
  return [salesDatasetSeed(), shipmentsDatasetSeed(), settlementsDatasetSeed()];
}
