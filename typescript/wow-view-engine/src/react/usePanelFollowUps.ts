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

import { useEffect, useMemo, useRef } from 'react';
import type {
  AnalysisViewConfig,
  DataViewConfig,
  FilterNode,
  RecordViewConfig,
  ViewConfig,
} from '../model/index.js';
import { drillFilter, narrowsTo } from '../analysis/index.js';
import { ranFilter } from './ranFilter.js';
import { defaultRecordConfig } from '../record/index.js';
import type {
  DashboardOrigin,
  GroupNaming,
  HandOver,
  ViewNavigation,
  ViewRuntime,
} from '../runtime/index.js';
import {
  handedConditions,
  withFilterMode,
  withHandedFilter,
} from '../runtime/navigation.js';
import { useViewRuntime } from './useViewRuntime.js';
import type { WorkbenchController } from './useWorkbench.js';

/**
 * The part of a workbench the follow-up menu drives (`useAnalysisResult`):
 * what a dashboard panel hands it in place of one.
 * @experimental
 */
export type FollowUpHost = Pick<
  WorkbenchController,
  'state' | 'canDrill' | 'drill' | 'follow'
>;

export interface PanelFollowUpsOptions {
  /**
   * The host's route a follow-up opens through; without one nothing can
   * open, and the menu is not offered.
   */
  navigate?: ((to: ViewNavigation) => void) | undefined;
  /** What the panel's view takes off the page, read at the press. */
  handOver(): HandOver | null;
}

/** A view that takes nothing off the page it leaves. */
const NOTHING_HANDED: HandOver = { scopeFilter: null, filter: null };

/**
 * The follow-ups on a dashboard panel's groups: the analysis view's
 * own menu — the records behind a group, the question split by another
 * dimension, the question of the group alone — each opened through the
 * host's route (`navigate`) as a view nobody saved, rather than beside the
 * panel: a board has no "beside". Without a route there is nothing to open,
 * and the menu is not offered at all.
 *
 * What opens takes what the panel's view takes off the page (`handOver`,
 * read at the press, D26 Q30): what the page holds as its scope, which
 * nobody in the workbench takes off; the reader's values as conditions of
 * its own beside the view's and the group's, which they can — so the
 * workbench shows what the panel showed. And the board it came from, for
 * the way back (Q33).
 */
export function usePanelFollowUps(
  runtime: ViewRuntime<DataViewConfig> | null,
  { navigate, handOver }: PanelFollowUpsOptions,
): FollowUpHost {
  const state = useViewRuntime(runtime);
  // Read at the press rather than on render: the board's filters move
  // without this panel's view changing.
  const latest = useRef(handOver);
  useEffect(() => {
    latest.current = handOver;
  }, [handOver]);
  return useMemo(() => {
    const definition = runtime?.definition;
    const canDrill =
      navigate !== undefined &&
      runtime?.kind === 'analysis' &&
      definition?.kind === 'data' &&
      definition.record !== undefined;
    const handed = () => latest.current() ?? NOTHING_HANDED;
    return {
      state,
      canDrill,
      drill(
        conditions: readonly FilterNode[],
        title: string,
        subject?: string,
      ) {
        if (!canDrill || !runtime || !state || definition?.kind !== 'data')
          return;
        const away = handed();
        const config: RecordViewConfig = {
          ...defaultRecordConfig(definition, runtime.limits),
          // Under what the row ran under (#9918).
          filter: drillFilter(ranFilter(state, state.applied.filter), [
            ...handedConditions(away.filter),
            ...conditions,
          ]),
        };
        navigate?.({
          kind: 'unsaved',
          definitionId: definition.id,
          title,
          config: withFilterMode(config),
          scopeFilter: away.scopeFilter,
          ...naming(subject, conditions),
          ...origin(away.from),
        });
      },
      follow(
        config: ViewConfig,
        title: string,
        conditions: readonly FilterNode[],
        subject?: string,
      ) {
        if (!navigate || !runtime || config.kind !== 'analysis') return;
        navigate(
          unsaved(runtime, config, title, handed(), subject, conditions),
        );
      },
    };
  }, [runtime, state, navigate]);
}

/**
 * An analysis the board owns, opened in the workbench (「在工作台中打开」): it
 * has no saved view to open, so it goes as a view nobody saved, taking what
 * its panel takes off the board (`handOver`).
 */
export function ownedNavigation(
  runtime: ViewRuntime<DataViewConfig>,
  title: string,
  handOver: HandOver | null,
): ViewNavigation | null {
  const config = runtime.getSnapshot().applied;
  if (config.kind !== 'analysis') return null;
  return unsaved(runtime, config, title, handOver ?? NOTHING_HANDED);
}

/** An analysis nobody saved, under what it takes off the page. */
function unsaved(
  runtime: ViewRuntime<DataViewConfig>,
  config: AnalysisViewConfig,
  title: string,
  away: HandOver,
  subject?: string,
  conditions: readonly FilterNode[] = [],
): ViewNavigation {
  const handed = withHandedFilter(config, away.filter);
  // The group is in `config` already, and a stretch the board hands that lies
  // inside it takes its place there (`drillFilter`). The title names the
  // group, so what gave way goes back in, beside it.
  const lost = conditions.filter(
    one => narrowsTo(config.filter, [one]) && !narrowsTo(handed.filter, [one]),
  );
  return {
    kind: 'unsaved',
    definitionId: runtime.definition.id,
    title,
    config:
      lost.length === 0
        ? handed
        : withFilterMode({
            ...handed,
            filter: drillFilter(handed.filter, lost),
          }),
    scopeFilter: away.scopeFilter,
    ...naming(subject, conditions),
    ...origin(away.from),
  };
}

/**
 * What the title claims of the group, which the workbench reads to stop
 * claiming it once the reader takes the group off: the group's conditions
 * alone, not the board's, which the title never named.
 */
function naming(
  subject: string | undefined,
  conditions: readonly FilterNode[],
): { named?: GroupNaming } {
  return subject === undefined ? {} : { named: { subject, conditions } };
}

/** The board a view leaves, when it has one to go back to. */
function origin(from: DashboardOrigin | undefined): { from?: DashboardOrigin } {
  return from ? { from } : {};
}
