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

import { useMemo } from 'react';
import {
  fitCharts,
  type AnalysisProjection,
  type ChartFit,
} from '../analysis/index.js';
import { overlappingOf } from '../analysis/project.js';
import type {
  AnalysisGroup,
  AnalysisViewConfig,
  ChartType,
  DataViewDefinition,
  ViewConfig,
} from '../model/index.js';
import type { AnalysisFieldOption } from './analysisFields.js';
import type { AnalysisEditorController } from './useAnalysisEditor.js';

/** What was asked, and what came back of it, as far as it is known. */
export interface AskedShape {
  /** The question on screen or on its way; undefined before any was asked. */
  question: AnalysisViewConfig | undefined;
  /** The rows on screen. */
  view: AnalysisProjection | null;
  /** The question's metrics that are moments. */
  moments: ReadonlySet<string>;
  /** The question's dimensions whose groups overlap. */
  overlapping: ReadonlySet<string>;
  definition: DataViewDefinition | undefined;
  /** The view's draft, judged while nothing was asked. */
  draft: ViewConfig | undefined;
}

/**
 * What the chart picker offers. Over rows, the shape that ran and the rows
 * themselves: a funnel over one dimension takes its stages from them the
 * moment it is picked (`withStagesFrom`), so only they say whether it has
 * the two it needs. Before anything ran — a saved view whose chart is
 * refused runs nothing — the draft's shape, and the stages its chart
 * already names: picking from there is how such a view is repaired.
 */
export function useChartFits(
  analysis: Pick<
    AnalysisEditorController,
    'chart' | 'fields' | 'groups' | 'metrics' | 'moments'
  >,
  { question, view, moments, overlapping, definition, draft }: AskedShape,
): Record<ChartType, ChartFit> {
  // Left out once a question is known, so that an edit judges nothing again.
  const unasked = question ? undefined : draft;
  return useMemo(
    () =>
      question
        ? fitCharts({
            groups: question.groups,
            metrics: question.metrics,
            moments,
            overlapping,
            steps: stepsOf(question.groups, analysis.fields),
            ...(view ? { rows: view.rows } : {}),
          })
        : fitCharts({
            groups: analysis.groups,
            metrics: analysis.metrics,
            moments: analysis.moments,
            ...(definition?.analysis && unasked?.kind === 'analysis'
              ? { overlapping: overlappingOf(definition, unasked) }
              : {}),
            steps: stepsOf(analysis.groups, analysis.fields),
            chart: analysis.chart,
          }),
    [
      question,
      view,
      moments,
      overlapping,
      definition,
      unasked,
      analysis.groups,
      analysis.metrics,
      analysis.moments,
      analysis.chart,
      analysis.fields,
    ],
  );
}

/**
 * The dimensions, by alias, whose field the definition declares the steps of
 * one process (`AggregationFieldCapability.steps`): a funnel is offered as
 * fitting over these alone.
 */
function stepsOf(
  groups: readonly AnalysisGroup[],
  fields: readonly AnalysisFieldOption[],
): ReadonlySet<string> {
  const declared = new Set(
    fields.filter(field => field.steps).map(field => field.field),
  );
  return new Set(
    groups
      .filter(group => declared.has(group.field ?? ''))
      .map(group => group.alias),
  );
}
