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
  currencyPathOf,
  AggregationMetricTypes,
  type DataViewDefinition,
  type SummaryFunction,
} from '../model/index.js';
import { currencyCompanionAliases } from '../model/currency.js';
import { admitsMetricFilter } from '../model/metricFilter.js';
import { summaryAlias } from './summaryAlias.js';

/** What tells the currency of a total, and how it is asked for. */
export interface SummaryCurrency {
  /** The field holding each record's currency. */
  readonly field: string;
  /** The alias of one of its values. */
  readonly code: string;
  /** The alias of its distinct count. */
  readonly count: string;
  /** The alias of the count of amounts missing a currency (`checkMissing`). */
  readonly missing: string;
  /** Whether those are counted: not where every record holds a currency. */
  readonly checkMissing: boolean;
  /** Whether a record may lack the amount, which that count then asks after. */
  readonly nullableAmount: boolean;
}

/**
 * For a summary of money whose currency each record holds, what tells the
 * currency of its total: the currency field, and the aliases of its distinct
 * count, one of its values, and the count of amounts missing a currency,
 * which the total query asks beside it (`compileSummaries`). Asked only
 * where the source can answer them all, else `undefined`, and the total reads
 * in no currency. A count is in none.
 *
 * The first two take `DISTINCT_COUNT` and `ANY` on the currency field. The
 * third is left out where every record is proven to hold a currency
 * (`DefinitionNarrowing.nonNull`), and otherwise has to be one the source
 * answers (`countsMissing`): the rule of an analysis's own money
 * (`missingCurrencyCheck` of `src/analysis`, which gives the reasons), so that
 * the same amounts read alike in both.
 */
export function summaryCurrency(
  definition: DataViewDefinition,
  summary: { field: string; function: SummaryFunction },
): SummaryCurrency | undefined {
  if (summary.function === AggregationMetricTypes.COUNT) return undefined;
  const field = definition.fields.find(entry => entry.name === summary.field);
  const currency = field && currencyPathOf(field);
  if (currency === undefined) return undefined;
  const aggregation = definition.analysis?.fields.find(
    entry => entry.field === currency,
  );
  if (aggregation?.any !== true || aggregation.distinctCount !== true)
    return undefined;
  const nonNull = new Set(definition.narrowing?.nonNull);
  const checkMissing = !nonNull.has(currency);
  const nullableAmount = checkMissing && !nonNull.has(summary.field);
  if (
    checkMissing &&
    !countsMissing(
      definition,
      nullableAmount ? [currency, summary.field] : [currency],
    )
  )
    return undefined;
  return {
    field: currency,
    ...currencyCompanionAliases(summaryAlias(summary.field, summary.function)),
    checkMissing,
    nullableAmount,
  };
}

/**
 * Whether the source counts records by whether `names` hold a value: it
 * counts, takes a check for null at each of them and a condition of a metric's
 * own on each, and hides no group for the few records behind such a condition.
 */
function countsMissing(
  { analysis, fields, narrowing }: DataViewDefinition,
  names: readonly string[],
): boolean {
  if (analysis?.count !== true || analysis.hidesGroups === true) return false;
  return names.every(
    name =>
      !narrowing?.presenceDenied?.includes(name) &&
      admitsMetricFilter(
        narrowing,
        name,
        analysis.fields.find(entry => entry.field === name),
        fields.find(entry => entry.name === name),
      ),
  );
}
