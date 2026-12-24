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

import { AGGREGATION_LIMITS } from '@ahoo-wang/wow-client/dsl';
import {
  DEFAULT_RUNTIME_LIMITS,
  type AnalysisCapability,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type RuntimeLimits,
} from '../model/index.js';

const DEFAULT_LIMIT = 100;

/**
 * The range 「前 N 组」 may take, and the N it stands for when nobody said one.
 *
 * `max` is the lowest of three ceilings — the capability's `maxLimit`, the
 * runtime's `maxAnalysisRows` and Wow's own `AGGREGATION_LIMITS.MAX_LIMIT` —
 * because a declaration may only lower what the layers under it allow; the
 * least is 1, since Wow refuses a limit under it. It is also the most rows
 * any query the engine compiles asks for — the probe row
 * (`analysisProbeLimit`) and the split's whole (`splitWholeConfig`)
 * included — since `maxAnalysisRows` is what the server admits: a Wow
 * server's HTTP guard refuses more than 1,000 by default (D42).
 *
 * `fallback` is where a new view starts, and what an emptied 「前 N 组」
 * field means: the model has no "no limit" (Wow answers at most `MAX_LIMIT`
 * rows whatever is asked), so the honest reading of a blank is the number a
 * view would have started at.
 *
 * One function for the three readers — the default config, the admission
 * rule and the tray's field — so the bounds a field says out loud are the
 * ones Apply is refused by, never a second copy of them.
 * @experimental
 */
export interface AnalysisLimitBounds {
  max: number;
  fallback: number;
}

/**
 * Computes effective analysis row/group limit bounds for `definition`.
 * @experimental
 */
export function limitBounds(
  capability: Pick<AnalysisCapability, 'limits'> | undefined,
  limits: Pick<RuntimeLimits, 'maxAnalysisRows'> = DEFAULT_RUNTIME_LIMITS,
): AnalysisLimitBounds {
  const max = Math.min(
    capability?.limits?.maxLimit ?? Number.POSITIVE_INFINITY,
    limits.maxAnalysisRows,
    AGGREGATION_LIMITS.MAX_LIMIT,
  );
  return {
    max,
    fallback: Math.min(capability?.limits?.defaultLimit ?? DEFAULT_LIMIT, max),
  };
}

/**
 * The row count the grouped query asks for: one more than the configured
 * limit.
 *
 * An aggregation answers at most `limit` rows and says nothing about what it
 * left out, so a table that came back exactly full used to be reported as
 * "may have been cut short" — a grouping of exactly that size and a larger
 * one cut down to it look the same. Asking for one row more turns the guess
 * into an answer: the probe row either comes back, and there are more groups,
 * or it does not, and there are not. `projectAnalysis` drops it again, so the
 * reader still sees the `limit` rows they asked for.
 *
 * The extra row never passes a ceiling — the capability's own `maxLimit`,
 * the runtime's `maxAnalysisRows` (what the server admits, D42) and Wow's
 * `AGGREGATION_LIMITS.MAX_LIMIT`, the least of which `limitBounds` reads —
 * because a query beyond any is refused rather than answered, and trading the whole result for a probe is
 * not a trade worth making. A configured limit already sitting on that
 * ceiling therefore gets no probe at all: there is no row left to ask for,
 * and that one case keeps the old "may have been cut short".
 *
 * An analysis with no grouping asks one question and gets one row, so there
 * is nothing a ceiling could cut and nothing to probe for.
 */
export function analysisProbeLimit(
  definition: DataViewDefinition,
  config: AnalysisViewConfig,
  limits?: Pick<RuntimeLimits, 'maxAnalysisRows'>,
): number {
  const limit = config.limit;
  // The limit is read as the untrusted number it is: `validateAnalysis`
  // refuses anything but a positive integer, but this is exported and a host
  // may compile a config nothing admitted. Passing it through unchanged
  // leaves that refusal to Wow, where it already was.
  if (config.groups.length === 0 || !Number.isInteger(limit) || limit < 1)
    return limit;
  return Math.min(limit + 1, limitBounds(definition.analysis, limits).max);
}
