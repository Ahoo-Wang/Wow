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
  AggregationMetricType,
  PagingMode,
  QueryFieldRoles,
  QueryModels,
  QuerySemanticTypes,
  QueryValueTypes,
  SensitivityLevel,
  type DatasetAccessDescriptor,
  type QueryModelDescriptor,
  type SemanticMetricDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import type { RecordData } from '@ahoo-wang/wow-view-engine';
import {
  CATEGORY_ENUMS,
  CHANNEL_ENUMS,
  DATE_OPS,
  DISPLAY_ONLY_OPS,
  ENUM_OPS,
  LIMITS,
  NUM_OPS,
  ORDER_STATUS_ENUMS,
  REGION_ENUMS,
  analysisDescriptor,
  dateAgg,
  field,
  numericAgg,
  termsAgg,
  type RetailDatasetSeed,
} from './retailSchemaHelpers.js';

function salesMetrics(): SemanticMetricDescriptor[] {
  return [
    {
      name: 'gmv',
      title: '成交总额',
      description: '已支付订单实付金额合计',
      metric: {
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.SUM,
        expression: {
          type: AggregationExpressionType.FIELD,
          field: 'amount',
        },
        alias: 'gmv',
      },
    },
    {
      name: 'order_count',
      title: '订单数',
      description: '统计范围内的有效订单笔数',
      metric: {
        type: AggregationMetricType.COUNT,
        alias: 'order_count',
      },
    },
    {
      name: 'avg_order_value',
      title: '客单价',
      description: '单笔订单平均成交金额',
      metric: {
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.AVG,
        expression: {
          type: AggregationExpressionType.FIELD,
          field: 'amount',
        },
        alias: 'avg_order_value',
      },
    },
  ];
}

export function buildSalesPanoramaSeed(
  access?: DatasetAccessDescriptor,
): RetailDatasetSeed {
  const descriptor: QueryModelDescriptor = {
    model: QueryModels.DATASET,
    version: 'retail-sales-panorama-v1',
    timeZone: 'Asia/Shanghai',
    record: {
      identity: 'order_no',
      paging: [PagingMode.PAGED, PagingMode.CURSOR],
      rootOperators: [],
    },
    analysis: analysisDescriptor('order_time'),
    limits: LIMITS,
    metrics: salesMetrics(),
    ...(access ? { access } : {}),
    fields: [
      field('order_no', '订单号', {
        role: QueryFieldRoles.IDENTITY,
        group: '交易信息',
        semantic: {
          type: QuerySemanticTypes.REFERENCE,
          contextName: 'ordering',
          aggregateName: 'order',
          tenantField: 'tenant_id',
        },
        aggregate: termsAgg(),
      }),
      field('order_time', '下单时间', {
        role: QueryFieldRoles.EVENT_TIME,
        group: '交易信息',
        types: [QueryValueTypes.STRING],
        operators: DATE_OPS,
        semantic: { type: QuerySemanticTypes.TEMPORAL_DATE },
        aggregate: dateAgg(),
      }),
      field('channel', '销售渠道', {
        group: '交易信息',
        operators: ENUM_OPS,
        enumValues: CHANNEL_ENUMS,
        aggregate: termsAgg(),
      }),
      field('region', '所属大区', {
        group: '交易信息',
        operators: ENUM_OPS,
        enumValues: REGION_ENUMS,
        aggregate: termsAgg(),
      }),
      field('category', '商品类目', {
        group: '商品信息',
        operators: ENUM_OPS,
        enumValues: CATEGORY_ENUMS,
        aggregate: termsAgg(),
      }),
      field('product_id', '商品编号', {
        group: '商品信息',
        semantic: {
          type: QuerySemanticTypes.REFERENCE,
          contextName: 'catalog',
          aggregateName: 'product',
          tenantField: 'tenant_id',
        },
        aggregate: termsAgg(),
      }),
      field('product_name', '商品名称', {
        group: '商品信息',
        aggregate: termsAgg(),
      }),
      field('customer_id', '客户编号', {
        group: '客户信息',
        semantic: {
          type: QuerySemanticTypes.REFERENCE,
          contextName: 'crm',
          aggregateName: 'customer',
          tenantField: 'tenant_id',
        },
        aggregate: termsAgg(),
      }),
      field('customer_name', '客户姓名', {
        group: '客户信息',
        aggregate: termsAgg(),
      }),
      field('customer_phone', '客户手机号', {
        group: '客户信息',
        operators: DISPLAY_ONLY_OPS,
        sortable: false,
        sensitivity: {
          level: SensitivityLevel.DISPLAY,
          comparable: true,
          aggregatable: false,
          mask: 'MASK',
        },
      }),
      field('amount', '成交金额', {
        group: '金额指标',
        types: [QueryValueTypes.DECIMAL],
        operators: NUM_OPS,
        semantic: { type: QuerySemanticTypes.MONEY, currency: 'CNY', scale: 2 },
        aggregate: numericAgg(),
      }),
      field('quantity', '购买件数', {
        group: '金额指标',
        types: [QueryValueTypes.INTEGER],
        operators: NUM_OPS,
        aggregate: numericAgg(),
      }),
      field('order_status', '订单状态', {
        group: '交易信息',
        operators: ENUM_OPS,
        enumValues: ORDER_STATUS_ENUMS,
        aggregate: termsAgg(),
      }),
      field('tenant_id', '租户', {
        role: QueryFieldRoles.TENANT_ID,
        operators: ENUM_OPS,
        sortable: false,
      }),
    ],
    elements: [],
    dynamic: [],
    constraints: [],
  };

  const rows: RecordData[] = [
    {
      order_no: 'ORD-20260925-01',
      order_time: '2026-09-25T09:30:00Z',
      channel: '天猫旗舰店',
      region: '华东',
      category: '卫浴织物',
      product_id: 'SKU-BT-70140',
      product_name: '竹纤维浴巾 70×140',
      customer_id: 'C-8812',
      customer_name: '周涛',
      customer_phone: '138****0137',
      amount: 276,
      quantity: 4,
      order_status: '待发货',
      tenant_id: 'qimu-retail',
    },
    {
      order_no: 'ORD-20260922-02',
      order_time: '2026-09-22T14:15:00Z',
      channel: '抖音直播',
      region: '华南',
      category: '卫浴织物',
      product_id: 'SKU-BT-70140',
      product_name: '竹纤维浴巾 70×140',
      customer_id: 'C-8845',
      customer_name: '林清',
      customer_phone: '139****4421',
      amount: 207,
      quantity: 3,
      order_status: '已发货',
      tenant_id: 'qimu-retail',
    },
    {
      order_no: 'ORD-20260918-03',
      order_time: '2026-09-18T11:20:00Z',
      channel: '小程序',
      region: '华东',
      category: '床品家纺',
      product_id: 'SKU-BD-200230',
      product_name: '纯棉四件套 200×230',
      customer_id: 'C-8812',
      customer_name: '周涛',
      customer_phone: '138****0137',
      amount: 598,
      quantity: 1,
      order_status: '已完成',
      tenant_id: 'qimu-retail',
    },
    {
      order_no: 'ORD-20260912-04',
      order_time: '2026-09-12T16:40:00Z',
      channel: '线下门店',
      region: '华北',
      category: '餐厨收纳',
      product_id: 'SKU-KT-480',
      product_name: '便携保温杯 480ml',
      customer_id: 'C-8890',
      customer_name: '陈明',
      customer_phone: '136****7890',
      amount: 258,
      quantity: 2,
      order_status: '已完成',
      tenant_id: 'qimu-retail',
    },
    {
      order_no: 'ORD-20260828-05',
      order_time: '2026-08-28T10:10:00Z',
      channel: '小程序',
      region: '华东',
      category: '卫浴织物',
      product_id: 'SKU-BT-70140',
      product_name: '竹纤维浴巾 70×140',
      customer_id: 'C-8812',
      customer_name: '周涛',
      customer_phone: '138****0137',
      amount: 138,
      quantity: 2,
      order_status: '已完成',
      tenant_id: 'qimu-retail',
    },
    {
      order_no: 'ORD-20260819-06',
      order_time: '2026-08-19T18:05:00Z',
      channel: '天猫旗舰店',
      region: '西南',
      category: '床品家纺',
      product_id: 'SKU-BD-200230',
      product_name: '纯棉四件套 200×230',
      customer_id: 'C-8910',
      customer_name: '赵雪',
      customer_phone: '137****6612',
      amount: 1196,
      quantity: 2,
      order_status: '已完成',
      tenant_id: 'qimu-retail',
    },
    {
      order_no: 'ORD-20260726-07',
      order_time: '2026-07-26T08:50:00Z',
      channel: '抖音直播',
      region: '华南',
      category: '餐厨收纳',
      product_id: 'SKU-KT-102',
      product_name: '实木筷子礼盒',
      customer_id: 'C-8845',
      customer_name: '林清',
      customer_phone: '139****4421',
      amount: 168,
      quantity: 2,
      order_status: '已完成',
      tenant_id: 'qimu-retail',
    },
    {
      order_no: 'ORD-20260715-08',
      order_time: '2026-07-15T12:30:00Z',
      channel: '小程序',
      region: '华东',
      category: '餐厨收纳',
      product_id: 'SKU-KT-480',
      product_name: '便携保温杯 480ml',
      customer_id: 'C-8812',
      customer_name: '周涛',
      customer_phone: '138****0137',
      amount: 387,
      quantity: 3,
      order_status: '已完成',
      tenant_id: 'qimu-retail',
    },
  ];

  return {
    context: 'retail',
    dataset: 'sales_panorama',
    title: '销售与商品全景',
    description:
      '汇总全渠道商品成交金额、订单量、客单价及关联客户与门店维度，按分钟近实时更新',
    tags: ['销售分析', '商品经营'],
    version: '2026.09.27',
    updatedLabel: '2 分钟前更新',
    scopeSummary: '覆盖近 90 天全渠道有效订单',
    metricGlossary: [
      '成交总额：已支付订单实付金额合计（含券后净额）',
      '客单价：成交总额除以有效订单数',
    ],
    descriptor,
    rows,
  };
}

export function buildLiveOrderLedgerSeed(): RetailDatasetSeed {
  const sales = buildSalesPanoramaSeed();
  const descriptor: QueryModelDescriptor = {
    ...sales.descriptor,
    fields: [
      ...sales.descriptor.fields.filter(f => f.path !== 'customer_phone'),
      field('warehouse', '发货仓', {
        group: '履约信息',
        aggregate: termsAgg(),
      }),
    ],
  };
  const warehouses = ['苏州中心仓', '广州华南仓', '北京顺义仓'];
  const rows = sales.rows.map((row, index) => ({
    ...row,
    warehouse: warehouses[index % warehouses.length],
  }));

  return {
    context: 'retail',
    dataset: 'live_order_ledger',
    title: '实时订单台账',
    description:
      '面向客服与履约团队实时查单、核对发货仓进度，并在行内直接完成发货或取消操作',
    tags: ['日常履约', '销售分析'],
    version: '2026.09.27',
    updatedLabel: '实时同步中',
    scopeSummary: '覆盖全部待履约及近 30 天已签收订单',
    metricGlossary: ['订单金额：含运费与优惠后的实付总金额'],
    descriptor,
    rows,
  };
}
