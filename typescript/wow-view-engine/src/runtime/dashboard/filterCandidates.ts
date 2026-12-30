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

import { dequal } from 'dequal';
import type { DataViewDefinition, FilterTree } from '../../model/index.js';
import type { ValueCandidates } from '../../analysis/index.js';
import type {
  ValueCandidateSource,
  ValueCandidateSources,
} from '../valueCandidates.js';
import { isViewCommandError } from '../write.js';

/**
 * One field a filter is wired to, as a candidate source is asked about it:
 * the panel it is on, the definition it belongs to, and the condition its
 * values are counted under — the host's scope, in that panel's names.
 */
interface CandidateTarget {
  panelId: string;
  definition: DataViewDefinition;
  field: string;
  scope: () => FilterTree | null;
}

interface ScopedCandidateSource {
  scope: () => FilterTree | null;
  source: ValueCandidateSource;
}

/** Builds the candidate sources of one definition under one scope. */
export type CandidateSourceFactory = (
  definition: DataViewDefinition,
  scope: () => FilterTree | null,
) => ValueCandidateSources;

/**
 * What a text filter offers to pick from (「值从哪来：接上的字段」):
 * the values of every field it is wired to, counted from the data the way a
 * text condition's are (`ValueCandidateSources`, #1768), one list across the
 * board. Within one definition and field, each distinct scope is asked once
 * (an unscoped panel alone when present), keeping the larger count and
 * `complete: false` when scopes are combined; across different definitions,
 * counts add — the records the filter would find across the board. Where one
 * of the sources hides the groups of few records, the merged list may lack
 * values too, and says so (`ValueCandidates.hidesGroups`).
 *
 * A source is handed out once per filter for as long as it asks the same
 * fields, so an editor may key an effect on it; the answers belong to the
 * scope they were asked under and are forgotten with it (`reset`).
 */
export class FilterCandidates {
  private readonly panels = new Map<string, ValueCandidateSources>();
  private readonly merged = new Map<
    string,
    { key: string; source: ValueCandidateSource | null }
  >();

  constructor(private readonly make: CandidateSourceFactory | undefined) {}

  /** The source of one filter over its targets; `null` when none offers any. */
  of(
    name: string,
    targets: readonly CandidateTarget[],
  ): ValueCandidateSource | null {
    const make = this.make;
    if (!make) return null;
    const byField = new Map<string, CandidateTarget[]>();
    for (const target of targets) {
      const fieldKey = `${target.definition.id}\u0000${target.field}`;
      const list = byField.get(fieldKey);
      if (list) list.push(target);
      else byField.set(fieldKey, [target]);
    }
    const key = [...byField.entries()]
      .map(
        ([fieldKey, group]) =>
          `${fieldKey}\u0000${group.map(target => target.panelId).join('\u0002')}`,
      )
      .join('\u0001');
    const held = this.merged.get(name);
    if (held?.key === key) return held.source;

    const groups: ScopedCandidateSource[][] = [];
    for (const group of byField.values()) {
      const offered = group.flatMap(target => {
        const at = `${target.panelId}\u0000${target.definition.id}`;
        let sources = this.panels.get(at);
        if (!sources) {
          try {
            sources = make(target.definition, target.scope);
          } catch (error) {
            // A definition the engine will not build a source for offers no
            // values; the panel itself says why (#9890).
            if (!isViewCommandError(error)) throw error;
            return [];
          }
          this.panels.set(at, sources);
        }
        const source = sources.of(target.field);
        return source ? [{ scope: target.scope, source }] : [];
      });
      if (offered.length > 0) groups.push(offered);
    }
    const source: ValueCandidateSource | null =
      groups.length === 0
        ? null
        : {
            field: name,
            search: async (query, signal) =>
              mergeAnswers(
                await Promise.all(
                  groups.map(group => searchFieldGroup(group, query, signal)),
                ),
              ),
          };
    this.merged.set(name, { key, source });
    return source;
  }

  /** Forgets every answer: the scope they were asked under changed. */
  reset(): void {
    for (const sources of this.panels.values()) sources.reset();
  }
}

/**
 * Searches one `(definition, field)` across its wired panels: asks an unscoped
 * panel alone when one exists, otherwise asks each distinct scope once and
 * merges overlapping scopes with the larger count and `complete: false`.
 */
async function searchFieldGroup(
  group: readonly ScopedCandidateSource[],
  query: string,
  options?: Parameters<ValueCandidateSource['search']>[1],
): Promise<ValueCandidates> {
  const evaluated = group.map(entry => ({
    scope: entry.scope(),
    source: entry.source,
  }));
  const unscoped = evaluated.find(entry => entry.scope === null);
  if (unscoped) return unscoped.source.search(query, options);

  const distinct: typeof evaluated = [];
  for (const entry of evaluated) {
    if (!distinct.some(seen => dequal(seen.scope, entry.scope))) {
      distinct.push(entry);
    }
  }
  const answers = await Promise.all(
    distinct.map(entry => entry.source.search(query, options)),
  );
  if (answers.length === 1) return answers[0];
  return mergeScopeAnswers(answers);
}

/** Answers from distinct scopes on one field: keep the larger count, never complete. */
function mergeScopeAnswers(
  answers: readonly ValueCandidates[],
): ValueCandidates {
  const counts = new Map<string, number>();
  for (const answer of answers)
    for (const { value, count } of answer.values)
      counts.set(value, Math.max(counts.get(value) ?? 0, count));
  return {
    values: sortCounts(counts),
    complete: false,
    ...hiddenGroupsOf(answers),
  };
}

/** Several answers across distinct fields as one: the same value once, its counts added. */
function mergeAnswers(answers: readonly ValueCandidates[]): ValueCandidates {
  if (answers.length === 1) return answers[0];
  const counts = new Map<string, number>();
  for (const answer of answers)
    for (const { value, count } of answer.values)
      counts.set(value, (counts.get(value) ?? 0) + count);
  return {
    values: sortCounts(counts),
    complete: answers.every(answer => answer.complete),
    ...hiddenGroupsOf(answers),
  };
}

/** The mark of a merged list, one of whose sources may have left values out. */
function hiddenGroupsOf(
  answers: readonly ValueCandidates[],
): Pick<ValueCandidates, 'hidesGroups'> {
  return answers.some(answer => answer.hidesGroups)
    ? { hidesGroups: true }
    : {};
}

function sortCounts(counts: ReadonlyMap<string, number>) {
  return [...counts.entries()]
    .map(([value, count]) => ({ value, count }))
    .sort((a, b) =>
      a.count !== b.count ? b.count - a.count : a.value < b.value ? -1 : 1,
    );
}
