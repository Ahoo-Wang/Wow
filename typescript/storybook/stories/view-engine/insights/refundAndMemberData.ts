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
  TimeUnit,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import type { RecordData } from '@ahoo-wang/wow-view-engine';
import {
  CHANNEL_ENUMS,
  DATE_OPS,
  ENUM_OPS,
  LIMITS,
  NUM_OPS,
  REFUND_REASON_ENUMS,
  REFUND_STATUS_ENUMS,
  REGION_ENUMS,
  TIER_ENUMS,
  analysisDescriptor,
  dateAgg,
  field,
  numericAgg,
  termsAgg,
  type RetailDatasetSeed,
} from './retailSchemaHelpers.js';

export function buildRefundAttributionSeed(): RetailDatasetSeed {
  const descriptor: QueryModelDescriptor = {
    model: QueryModels.DATASET,
    version: 'retail-refund-attribution-v1',
    timeZone: 'Asia/Shanghai',
    record: {
      identity: 'refund_no',
      paging: [PagingMode.PAGED],
      rootOperators: [],
    },
    analysis: analysisDescriptor('refund_time'),
    limits: LIMITS,
    metrics: [
      {
        name: 'refund_total',
        title: '退款总额',
        description: '售后退款单实退金额合计',
        metric: {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'refund_amount',
          },
          alias: 'refund_total',
        },
      },
      {
        name: 'refund_count',
        title: '退款单数',
        metric: {
          type: AggregationMetricType.COUNT,
          alias: 'refund_count',
        },
      },
    ],
    fields: [
      field('refund_no', '退款单号', {
        role: QueryFieldRoles.IDENTITY,
        group: '售后信息',
        aggregate: termsAgg(),
      }),
      field('order_no', '关联订单', {
        group: '售后信息',
        semantic: {
          type: QuerySemanticTypes.REFERENCE,
          contextName: 'ordering',
          aggregateName: 'order',
          tenantField: 'tenant_id',
        },
        aggregate: termsAgg(),
      }),
      field('refund_time', '申请时间', {
        role: QueryFieldRoles.EVENT_TIME,
        group: '售后信息',
        types: [QueryValueTypes.STRING],
        operators: DATE_OPS,
        semantic: { type: QuerySemanticTypes.TEMPORAL_DATE },
        aggregate: dateAgg(),
      }),
      field('channel', '销售渠道', {
        group: '商品与渠道',
        operators: ENUM_OPS,
        enumValues: CHANNEL_ENUMS,
        aggregate: termsAgg(),
      }),
      field('region', '所属大区', {
        group: '商品与渠道',
        operators: ENUM_OPS,
        enumValues: REGION_ENUMS,
        aggregate: termsAgg(),
      }),
      field('product_id', '商品编号', {
        group: '商品与渠道',
        semantic: {
          type: QuerySemanticTypes.REFERENCE,
          contextName: 'catalog',
          aggregateName: 'product',
          tenantField: 'tenant_id',
        },
        aggregate: termsAgg(),
      }),
      field('product_name', '商品名称', {
        group: '商品与渠道',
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
      field('refund_reason', '退款原因', {
        group: '售后信息',
        operators: ENUM_OPS,
        enumValues: REFUND_REASON_ENUMS,
        aggregate: termsAgg(),
      }),
      field('refund_amount', '退款金额', {
        group: '金额指标',
        types: [QueryValueTypes.DECIMAL],
        operators: NUM_OPS,
        semantic: { type: QuerySemanticTypes.MONEY, currency: 'CNY', scale: 2 },
        aggregate: numericAgg(),
      }),
      field('handle_hours', '处理时长', {
        group: '售后信息',
        types: [QueryValueTypes.INTEGER],
        operators: NUM_OPS,
        semantic: {
          type: QuerySemanticTypes.DURATION,
          timeUnit: TimeUnit.HOURS,
        },
        aggregate: numericAgg(),
      }),
      field('refund_status', '退款状态', {
        group: '售后信息',
        operators: ENUM_OPS,
        enumValues: REFUND_STATUS_ENUMS,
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
      refund_no: 'RF-20260926-01',
      order_no: 'ORD-20260925-01',
      refund_time: '2026-09-26T08:15:00Z',
      channel: '天猫旗舰店',
      region: '华东',
      product_id: 'SKU-BT-70140',
      product_name: '竹纤维浴巾 70×140',
      customer_id: 'C-8812',
      refund_reason: '色差或手感差异',
      refund_amount: 138,
      handle_hours: 4,
      refund_status: '处理中',
      tenant_id: 'qimu-retail',
    },
    {
      refund_no: 'RF-20260923-02',
      order_no: 'ORD-20260922-02',
      refund_time: '2026-09-23T11:40:00Z',
      channel: '抖音直播',
      region: '华南',
      product_id: 'SKU-BT-70140',
      product_name: '竹纤维浴巾 70×140',
      customer_id: 'C-8845',
      refund_reason: '尺码不符',
      refund_amount: 207,
      handle_hours: 6,
      refund_status: '已退款',
      tenant_id: 'qimu-retail',
    },
    {
      refund_no: 'RF-20260919-03',
      order_no: 'ORD-20260918-03',
      refund_time: '2026-09-19T09:10:00Z',
      channel: '小程序',
      region: '华东',
      product_id: 'SKU-BD-200230',
      product_name: '纯棉四件套 200×230',
      customer_id: 'C-8812',
      refund_reason: '拍错重拍',
      refund_amount: 598,
      handle_hours: 2,
      refund_status: '已退款',
      tenant_id: 'qimu-retail',
    },
    {
      refund_no: 'RF-20260914-04',
      order_no: 'ORD-20260912-04',
      refund_time: '2026-09-14T15:00:00Z',
      channel: '线下门店',
      region: '华北',
      product_id: 'SKU-KT-480',
      product_name: '便携保温杯 480ml',
      customer_id: 'C-8890',
      refund_reason: '物流破损',
      refund_amount: 129,
      handle_hours: 8,
      refund_status: '已退款',
      tenant_id: 'qimu-retail',
    },
    {
      refund_no: 'RF-20260830-05',
      order_no: 'ORD-20260828-05',
      refund_time: '2026-08-30T10:20:00Z',
      channel: '小程序',
      region: '华东',
      product_id: 'SKU-BT-70140',
      product_name: '竹纤维浴巾 70×140',
      customer_id: 'C-8812',
      refund_reason: '色差或手感差异',
      refund_amount: 69,
      handle_hours: 3,
      refund_status: '已退款',
      tenant_id: 'qimu-retail',
    },
  ];

  return {
    context: 'retail',
    dataset: 'refund_attribution',
    title: '售后退款归因',
    description:
      '追踪售后退款单的退款原因、退款金额、处理时长与关联商品，帮助运营定位高退货单品',
    tags: ['售后归因', '商品经营'],
    version: '2026.09.27',
    updatedLabel: '5 分钟前更新',
    scopeSummary: '覆盖近 90 天全部售后工单',
    metricGlossary: [
      '退款总额：审核通过与处理中的退款金额合计',
      '处理时长：客户提交售后至完成赔付的小时数',
    ],
    descriptor,
    rows,
  };
}

export function buildMemberRetentionSeed(): RetailDatasetSeed {
  const descriptor: QueryModelDescriptor = {
    model: QueryModels.DATASET,
    version: 'retail-member-retention-v1',
    timeZone: 'Asia/Shanghai',
    record: {
      identity: 'customer_id',
      paging: [PagingMode.PAGED],
      rootOperators: [],
    },
    analysis: analysisDescriptor('first_order_time'),
    limits: LIMITS,
    metrics: [
      {
        name: 'member_sales',
        title: '会员消费额',
        metric: {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'total_spent',
          },
          alias: 'member_sales',
        },
      },
    ],
    fields: [
      field('customer_id', '客户编号', {
        role: QueryFieldRoles.IDENTITY,
        semantic: {
          type: QuerySemanticTypes.REFERENCE,
          contextName: 'crm',
          aggregateName: 'customer',
          tenantField: 'tenant_id',
        },
        aggregate: termsAgg(),
      }),
      field('customer_name', '客户姓名', { aggregate: termsAgg() }),
      field('member_tier', '会员等级', {
        operators: ENUM_OPS,
        enumValues: TIER_ENUMS,
        aggregate: termsAgg(),
      }),
      field('first_order_time', '首购时间', {
        role: QueryFieldRoles.EVENT_TIME,
        types: [QueryValueTypes.STRING],
        operators: DATE_OPS,
        semantic: { type: QuerySemanticTypes.TEMPORAL_DATE },
        aggregate: dateAgg(),
      }),
      field('channel', '主要渠道', {
        operators: ENUM_OPS,
        enumValues: CHANNEL_ENUMS,
        aggregate: termsAgg(),
      }),
      field('region', '所属大区', {
        operators: ENUM_OPS,
        enumValues: REGION_ENUMS,
        aggregate: termsAgg(),
      }),
      field('order_count', '近 90 天单数', {
        types: [QueryValueTypes.INTEGER],
        operators: NUM_OPS,
        aggregate: numericAgg(),
      }),
      field('total_spent', '近 90 天消费额', {
        types: [QueryValueTypes.DECIMAL],
        operators: NUM_OPS,
        semantic: { type: QuerySemanticTypes.MONEY, currency: 'CNY', scale: 2 },
        aggregate: numericAgg(),
      }),
      field('repurchase_rate', '复购指数', {
        types: [QueryValueTypes.DECIMAL],
        operators: NUM_OPS,
        semantic: { type: QuerySemanticTypes.DECIMAL, scale: 2 },
        aggregate: numericAgg(),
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
      customer_id: 'C-8812',
      customer_name: '周涛',
      member_tier: '黑金会员',
      first_order_time: '2026-07-15T12:30:00Z',
      channel: '小程序',
      region: '华东',
      order_count: 4,
      total_spent: 1399,
      repurchase_rate: 0.85,
      tenant_id: 'qimu-retail',
    },
    {
      customer_id: 'C-8845',
      customer_name: '林清',
      member_tier: '黄金会员',
      first_order_time: '2026-07-26T08:50:00Z',
      channel: '抖音直播',
      region: '华南',
      order_count: 2,
      total_spent: 375,
      repurchase_rate: 0.62,
      tenant_id: 'qimu-retail',
    },
    {
      customer_id: 'C-8910',
      customer_name: '赵雪',
      member_tier: '黑金会员',
      first_order_time: '2026-08-19T18:05:00Z',
      channel: '天猫旗舰店',
      region: '西南',
      order_count: 3,
      total_spent: 1196,
      repurchase_rate: 0.78,
      tenant_id: 'qimu-retail',
    },
    {
      customer_id: 'C-8890',
      customer_name: '陈明',
      member_tier: '普通会员',
      first_order_time: '2026-09-12T16:40:00Z',
      channel: '线下门店',
      region: '华北',
      order_count: 1,
      total_spent: 258,
      repurchase_rate: 0.3,
      tenant_id: 'qimu-retail',
    },
  ];

  return {
    context: 'retail',
    dataset: 'member_retention',
    title: '会员复购与留存',
    description:
      '按首购渠道与会员等级统计近 90 天复购频次、累计消费与活跃客户分布',
    tags: ['会员运营', '销售分析'],
    version: '2026.09.27',
    updatedLabel: '今日 08:00 更新',
    scopeSummary: '覆盖已注册会员近 90 天消费记录',
    metricGlossary: [
      '会员消费额：会员在近 90 天内的累计实付金额',
      '复购指数：综合复购间隔与下单频次的留存得分',
    ],
    descriptor,
    rows,
  };
}
