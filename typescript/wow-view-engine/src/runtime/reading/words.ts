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
  AggregationDateParts,
  AggregationDateUnits,
  AggregationFunctions,
  AggregationMetricTypes,
} from '../../model/index.js';

/**
 * The words a file is written in, its headers and its cells, in each language
 * this package ships. The catalogues (`src/ui/messages`) take them from here,
 * so what writes a file without a surface says them as `/ui` does.
 */
export const fileWords = {
  en: {
    'label.value.yes': 'Yes',
    'label.value.no': 'No',
    // Several values in one cell, read as one list.
    'label.filter.join': ', ',
    // An aggregate of money whose records are in several currencies: no
    // amount, so it says what it is instead of a number.
    'label.value.mixed-currencies': 'Mixed currencies',
    'label.export.currency-column': '{field} (currency)',
    // The group of records with no value, as a table cell, an axis, a legend
    // and a file name it (the sentinel key itself never reaches the reader).
    'label.analysis.missing-group': '(empty)',
    // The empty string (`''`) where a condition or a group names it as a
    // value, kept distinct from a missing value (#10560).
    'label.value.blank': '(blank)',
    'label.chart.ongoing': '{period} (in progress)',
    'label.chart.cut-period': '{period} (part of it)',
    'label.chart.cut-ongoing': '{period} (part of it, in progress)',
    'label.summary.of': '{fn} of {field}',
    'label.analysis.row-count': 'Record count',
    [`label.summary.fn.${AggregationFunctions.SUM}` as const]: 'Sum',
    [`label.summary.fn.${AggregationFunctions.AVG}` as const]: 'Average',
    [`label.summary.fn.${AggregationFunctions.MIN}` as const]: 'Min',
    [`label.summary.fn.${AggregationFunctions.MAX}` as const]: 'Max',
    [`label.summary.fn.${AggregationMetricTypes.COUNT}` as const]: 'Count',
    // The same two functions over a column of moments. A date has no smallest
    // and no largest: it has a first and a last, and «Min of Created» reads as
    // a number that column never held. One word per meaning, so the number
    // keeps Min and Max and the moment gets its own pair; which of the two a
    // column speaks is decided by how it reads its cells (`summaryFunctionKey`).
    [`label.summary.fn.date.${AggregationFunctions.MIN}` as const]: 'Earliest',
    [`label.summary.fn.date.${AggregationFunctions.MAX}` as const]: 'Latest',
    // The analysis view's summaries are this same set, not a second one
    // (D20: one meaning per word). A record column offers the first five; an
    // analysis metric offers these as well, and both compose their header with
    // `label.summary.of`, so "Average of Amount" says one thing on either
    // screen.
    [`label.summary.fn.${AggregationFunctions.STDDEV}` as const]:
      'Standard deviation',
    [`label.summary.fn.${AggregationFunctions.VARIANCE}` as const]: 'Variance',
    [`label.summary.fn.${AggregationMetricTypes.DISTINCT_COUNT}` as const]:
      'Distinct count',
    [`label.summary.fn.${AggregationMetricTypes.PERCENTILE}` as const]:
      'Percentile',
    // The value on a group's earliest and latest record (FIRST / LAST): an
    // opening and a closing value, as a period's are named.
    [`label.summary.fn.${AggregationMetricTypes.FIRST}` as const]:
      'Opening value',
    [`label.summary.fn.${AggregationMetricTypes.LAST}` as const]:
      'Closing value',
    // "Any one of them", and the stress is on *any*: the backend returns some
    // value from the group and does not promise the same one twice. A header has
    // no room to say so; the summary menu does (`label.summary.fn.ANY.item`).
    [`label.summary.fn.${AggregationMetricTypes.ANY}` as const]: 'Any value',
    // A calendar part and a time dimension: a column says what one of its rows
    // spans, 「创建时间（按日）」, "Created (by day)". One key a unit rather than
    // the unit's own word in a pattern, because the English select says "By day"
    // and a header in the middle of a title says "by day".
    [`label.analysis.part.${AggregationDateParts.DAY_OF_WEEK}` as const]:
      '{field} (weekday)',
    [`label.analysis.part.${AggregationDateParts.HOUR_OF_DAY}` as const]:
      '{field} (hour of day)',
    [`label.analysis.part.${AggregationDateParts.DAY_OF_MONTH}` as const]:
      '{field} (day of month)',
    [`label.analysis.part.${AggregationDateParts.MONTH_OF_YEAR}` as const]:
      '{field} (month of year)',
    [`label.analysis.dated.${AggregationDateUnits.YEAR}` as const]:
      '{field} (by year)',
    [`label.analysis.dated.${AggregationDateUnits.QUARTER}` as const]:
      '{field} (by quarter)',
    [`label.analysis.dated.${AggregationDateUnits.MONTH}` as const]:
      '{field} (by month)',
    [`label.analysis.dated.${AggregationDateUnits.WEEK}` as const]:
      '{field} (by week)',
    [`label.analysis.dated.${AggregationDateUnits.DAY}` as const]:
      '{field} (by day)',
    [`label.analysis.dated.${AggregationDateUnits.HOUR}` as const]:
      '{field} (by hour)',
    [`label.analysis.dated.${AggregationDateUnits.MINUTE}` as const]:
      '{field} (by minute)',
    [`label.analysis.dated.${AggregationDateUnits.SECOND}` as const]:
      '{field} (by second)',
    // A conditioned metric's default name (D20 显示名), wherever the metric is
    // named — its column, the chart, the sort, 「只保留」: the one value the
    // condition keeps, else that it has one. `{metric}` is the metric as it
    // reads without one ("Sum of Amount"). Metabase says "Sum of Total where
    // Status is Shipped"; the whole condition is the header's description.
    'label.analysis.metric-where': '{metric} · {value}',
    'label.analysis.metric-conditioned': '{metric} · conditioned',
  },
  'zh-CN': {
    'label.value.yes': '是',
    'label.value.no': '否',
    'label.filter.join': '、',
    'label.value.mixed-currencies': '多种货币',
    'label.export.currency-column': '{field}（币种）',
    'label.analysis.missing-group': '（空）',
    'label.value.blank': '（空字符串）',
    'label.chart.ongoing': '{period}（进行中）',
    'label.chart.cut-period': '{period}（只含一段）',
    'label.chart.cut-ongoing': '{period}（只含一段，进行中）',
    'label.summary.of': '{field}的{fn}',
    'label.analysis.row-count': '记录数',
    [`label.summary.fn.${AggregationFunctions.SUM}` as const]: '总和',
    [`label.summary.fn.${AggregationFunctions.AVG}` as const]: '平均',
    [`label.summary.fn.${AggregationFunctions.MIN}` as const]: '最小',
    [`label.summary.fn.${AggregationFunctions.MAX}` as const]: '最大',
    [`label.summary.fn.${AggregationMetricTypes.COUNT}` as const]: '计数',
    [`label.summary.fn.date.${AggregationFunctions.MIN}` as const]: '最早',
    [`label.summary.fn.date.${AggregationFunctions.MAX}` as const]: '最晚',
    [`label.summary.fn.${AggregationFunctions.STDDEV}` as const]: '标准差',
    [`label.summary.fn.${AggregationFunctions.VARIANCE}` as const]: '方差',
    [`label.summary.fn.${AggregationMetricTypes.DISTINCT_COUNT}` as const]:
      '去重计数',
    [`label.summary.fn.${AggregationMetricTypes.PERCENTILE}` as const]:
      '百分位',
    [`label.summary.fn.${AggregationMetricTypes.FIRST}` as const]: '期初值',
    [`label.summary.fn.${AggregationMetricTypes.LAST}` as const]: '期末值',
    [`label.summary.fn.${AggregationMetricTypes.ANY}` as const]: '任一值',
    [`label.analysis.part.${AggregationDateParts.DAY_OF_WEEK}` as const]:
      '{field}（星期）',
    [`label.analysis.part.${AggregationDateParts.HOUR_OF_DAY}` as const]:
      '{field}（时段）',
    [`label.analysis.part.${AggregationDateParts.DAY_OF_MONTH}` as const]:
      '{field}（几号）',
    [`label.analysis.part.${AggregationDateParts.MONTH_OF_YEAR}` as const]:
      '{field}（月份）',
    [`label.analysis.dated.${AggregationDateUnits.YEAR}` as const]:
      '{field}（按年）',
    [`label.analysis.dated.${AggregationDateUnits.QUARTER}` as const]:
      '{field}（按季）',
    [`label.analysis.dated.${AggregationDateUnits.MONTH}` as const]:
      '{field}（按月）',
    [`label.analysis.dated.${AggregationDateUnits.WEEK}` as const]:
      '{field}（按周）',
    [`label.analysis.dated.${AggregationDateUnits.DAY}` as const]:
      '{field}（按日）',
    [`label.analysis.dated.${AggregationDateUnits.HOUR}` as const]:
      '{field}（按小时）',
    [`label.analysis.dated.${AggregationDateUnits.MINUTE}` as const]:
      '{field}（按分钟）',
    [`label.analysis.dated.${AggregationDateUnits.SECOND}` as const]:
      '{field}（按秒）',
    'label.analysis.metric-where': '{metric} · {value}',
    'label.analysis.metric-conditioned': '{metric} · 有条件',
  },
};

/** The key of a word a file is written in. */
export type FileWordKey = keyof (typeof fileWords)['en'];
