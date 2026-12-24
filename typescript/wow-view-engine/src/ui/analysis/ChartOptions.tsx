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

import { useMemo, useState, type RefObject } from 'react';
import { ArrowLeftIcon } from 'lucide-react';
import {
  isAdditiveMetric,
  measureColumns,
  momentColumns,
  optionTabs,
  type AnalysisColumnView,
  type ChartData,
  type OptionsTab,
  type Picked,
} from '../../analysis/index.js';
import type {
  AnalysisGroup,
  AnalysisMetric,
  ChartSpec,
  RecordData,
} from '../../model/index.js';
import {
  AggregationGroupTypes,
  AggregationDateUnits,
} from '../../model/index.js';
import { cn } from 'cn';
import {
  Tabs,
  TabsContent,
  TabsList,
  TabsTrigger,
} from '../components/tabs.js';
import { useColumnTitle, useValueLabel } from '../charts/family.js';
import { IconButton } from '../kit/IconButton.js';
import { LANDING_HEADING, TEXT_UI } from '../kit/layout.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { AxesTab } from './AxesTab.js';
import { DataTab } from './DataTab.js';
import { DisplayTab, TableDisplay } from './DisplayTab.js';
import { fiveNumberSets } from '../../analysis/boxplot.js';
import { ohlcSets } from '../../analysis/candlestick.js';
import type { OptionsPageProps, OptionsShape } from './optionControls.js';

interface ChartOptionsProps {
  picked: Picked;
  /** The chart, fitted to the shape that ran. */
  chart: ChartSpec;
  /** The config the rows were shaped by: what the slots may name. */
  groups: readonly AnalysisGroup[];
  metrics: readonly AnalysisMetric[];
  /** The result's columns, which title every alias and show every value. */
  columns: readonly AnalysisColumnView[];
  rows: readonly RecordData[];
  onChange(chart: ChartSpec): void;
  /** The table's one option, which is a query of its own and runs at once. */
  totals: boolean;
  onTotals(on: boolean): void;
  /** Back to the chart types. */
  onBack(): void;
  /** This level's heading, which the keyboard is put on (A1, `ChartPicker`). */
  headingRef?: RefObject<HTMLHeadingElement | null>;
  /** Why a derived line cannot be drawn over the rows on screen (Q53). */
  gapOf?: OptionsPageProps['gapOf'];
  /** A moving average's window when none is typed. */
  defaultWindow?: number;
  /** Why a card cannot say its period against a year before (D90). */
  yearAgoGapOf?: OptionsPageProps['yearAgoGapOf'];
  /** The chart as drawn over the rows on screen, where there are rows. */
  data?: ChartData;
  /** Tab requested by an outside action (e.g. status strip opening axes on an axis refusal). */
  requestedTab?: { tab: OptionsTab; token: number };
}

/**
 * The visualization panel's second level: the options of the
 * chart type in force, on up to three pages — data, display, axes — the
 * same pages whichever family it is, with each family filling them with
 * its own slots and settings. A change here redraws the rows on screen;
 * none sends a query.
 */
export function ChartOptions({
  picked,
  chart,
  groups,
  metrics,
  columns,
  rows,
  onChange,
  totals,
  onTotals,
  onBack,
  headingRef,
  gapOf,
  defaultWindow,
  yearAgoGapOf,
  data,
  requestedTab,
}: ChartOptionsProps) {
  const messages = useViewMessages();
  // Every slot's choices are named as the result's columns are titled —
  // 「金额的总和」, never the alias — and a funnel's stages as the group's
  // values show. Both read the catalogue this panel is drawn under.
  const column = useColumnTitle(columns);
  const label = useValueLabel(columns);
  const shape = useMemo<OptionsShape>(() => {
    // The metrics that are moments, which a mark never measures.
    const moments = momentColumns(columns);
    const choices = metrics.map(metric => ({
      value: metric.alias,
      label: column(metric.alias) ?? metric.alias,
    }));
    return {
      groups: groups.map(group => ({
        value: group.alias,
        label: column(group.alias) ?? group.alias,
      })),
      metrics: choices,
      quantities: choices.filter(choice => !moments.has(choice.value)),
      moments,
      additive: new Set(
        metrics.filter(isAdditiveMetric).map(metric => metric.alias),
      ),
      measures: measureColumns(columns),
      dated: new Set(
        columns
          .filter(column => column.dateUnit !== undefined)
          .map(column => column.alias),
      ),
      daily: new Set(
        groups
          .filter(
            group =>
              group.type === AggregationGroupTypes.DATE_HISTOGRAM &&
              group.unit === AggregationDateUnits.DAY,
          )
          .map(group => group.alias),
      ),
      fiveNumbers: fiveNumberSets(
        metrics,
        new Set(
          metrics
            .filter(metric => !moments.has(metric.alias))
            .map(metric => metric.alias),
        ),
      ),
      ohlc: ohlcSets(
        metrics,
        new Set(
          metrics
            .filter(metric => !moments.has(metric.alias))
            .map(metric => metric.alias),
        ),
      ),
    };
  }, [groups, metrics, columns, column]);
  const page = {
    chart,
    shape,
    rows,
    label,
    onChange,
    gapOf,
    defaultWindow,
    yearAgoGapOf,
    data,
  };
  const tabs = optionTabs(picked);
  const [tab, setTab] = useState<OptionsTab>(() =>
    requestedTab && tabs.includes(requestedTab.tab)
      ? requestedTab.tab
      : (tabs[0] ?? 'data'),
  );
  const [seenToken, setSeenToken] = useState(requestedTab?.token);
  if (requestedTab && requestedTab.token !== seenToken) {
    setSeenToken(requestedTab.token);
    if (tabs.includes(requestedTab.tab)) setTab(requestedTab.tab);
  }
  const current = tabs.includes(tab) ? tab : (tabs[0] ?? 'data');
  const name = messages.label(
    picked === 'table' ? 'label.layout.table' : `label.chart.type.${picked}`,
  );
  const pageOf = (which: OptionsTab) =>
    picked === 'table' ? (
      <TableDisplay
        totals={totals}
        whole={groups.length === 0}
        onTotals={onTotals}
      />
    ) : which === 'data' ? (
      <DataTab {...page} />
    ) : which === 'display' ? (
      <DisplayTab {...page} />
    ) : (
      <AxesTab {...page} />
    );
  return (
    <div
      data-slot="chart-options"
      data-chart-type={picked}
      className={cn('fve:flex fve:flex-col fve:gap-3 fve:p-3', TEXT_UI)}
    >
      <div className="fve:flex fve:items-center fve:gap-2">
        <IconButton
          label={messages.label('label.chart.options-back')}
          variant="ghost"
          size="icon-sm"
          onClick={onBack}
        >
          <ArrowLeftIcon />
        </IconButton>
        <h2 ref={headingRef} tabIndex={-1} className={LANDING_HEADING}>
          {messages.label('label.chart.options', { name })}
        </h2>
      </div>
      {tabs.length > 1 ? (
        <Tabs
          value={current}
          onValueChange={next => {
            if (typeof next === 'string' && tabs.includes(next as OptionsTab))
              setTab(next as OptionsTab);
          }}
        >
          <TabsList className="fve:w-full">
            {tabs.map(which => (
              <TabsTrigger key={which} value={which}>
                {messages.label(`label.chart.tab.${which}`)}
              </TabsTrigger>
            ))}
          </TabsList>
          {tabs.map(which => (
            <TabsContent
              key={which}
              value={which}
              className={cn('fve:flex fve:flex-col fve:gap-3', TEXT_UI)}
            >
              {pageOf(which)}
            </TabsContent>
          ))}
        </Tabs>
      ) : (
        <div className="fve:flex fve:flex-col fve:gap-3">{pageOf(current)}</div>
      )}
    </div>
  );
}
