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
import type {
  AnalysisViewConfig,
  FieldDefinition,
  FilterTree,
} from '../model/index.js';
import {
  compileAnalysis,
  narrowValueCandidates,
  readValueCandidates,
  validateAnalysis,
  valueCandidateField,
  valueCandidateNarrowing,
  valueCandidatesConfig,
  type ValueCandidates,
} from '../analysis/index.js';
import type { KernelContext } from './execute.js';
import { isCalledOff } from './failure/failures.js';
import { hasError } from './runtimeStore.js';
import type { ReadOptions } from '../store/ViewStore.js';
import { withScopeFilter } from './scope.js';

/**
 * The values a condition on one field may be picked from, counted from the
 * data (`valueCandidatesConfig`). Handed out by `ViewRuntime.valueCandidates`
 * once per field, so an editor may key an effect on it.
 */
export interface ValueCandidateSource {
  /** The field whose values these are, as the condition names it. */
  readonly field: string;
  /**
   * The most frequent values holding `query` (all of them while it is
   * blank). Rejects with what the source threw, and with the signal's reason
   * once it aborts.
   */
  search(query: string, options?: ReadOptions): Promise<ValueCandidates>;
}

/** Maximum cached candidate search answers kept per view runtime (#9904). */
const DEFAULT_MAX_CANDIDATE_ANSWERS = 128;

/**
 * Every candidate source of one data view, and what they have answered.
 *
 * An answer is kept for the life of the view, keyed by field and by what was
 * typed: a condition reopened, or a second condition on the same field, asks
 * nothing again. What narrows without asking is narrowed here — once the
 * unnarrowed list came back whole there is nothing more the source could
 * add, and a field that offers no substring or prefix condition cannot be
 * narrowed by the source at all — so the source is asked only for a question
 * whose answer is not already in hand. The list of a source that hides the
 * groups of few records never comes back whole (`readValueCandidates`), so
 * what is typed there is asked wherever the source can narrow it.
 *
 * The answers belong to the scope they were asked under. A host that
 * narrows the view to another tenant is asking about other records, so
 * `reset` forgets them, and an answer still on its way from before is not
 * kept.
 */
export class ValueCandidateSources {
  private readonly sources = new Map<string, ValueCandidateSource | null>();
  private readonly answers = new Map<string, ValueCandidates>();
  private readonly maxAnswers: number;
  private generation = 0;
  /** The scope the answers in hand were asked under (`scoped`). */
  private askedUnder: FilterTree | null = null;

  constructor(
    private readonly context: KernelContext,
    private readonly scope: () => FilterTree | null,
    maxAnswers = DEFAULT_MAX_CANDIDATE_ANSWERS,
  ) {
    this.maxAnswers = Math.max(
      1,
      Math.floor(maxAnswers) || DEFAULT_MAX_CANDIDATE_ANSWERS,
    );
  }

  /** The source of `field`, or `null` when its values are not offered. */
  of(name: string): ValueCandidateSource | null {
    if (!this.sources.has(name)) {
      const { definition, kinds } = this.context;
      const field = valueCandidateField(definition, name, kinds);
      this.sources.set(
        name,
        field
          ? {
              field: name,
              search: (query, options) =>
                this.search(field, query, options?.signal),
            }
          : null,
      );
    }
    return this.sources.get(name) ?? null;
  }

  /** Forgets every answer: the scope they were asked under has changed. */
  reset(): void {
    this.generation += 1;
    this.answers.clear();
  }

  private async search(
    field: FieldDefinition,
    query: string,
    signal?: AbortSignal,
  ): Promise<ValueCandidates> {
    const { kinds } = this.context;
    const scope = this.scoped();
    const text = query.trim();
    if (!text) return this.ask(field, '', scope, signal);
    const whole = this.readAnswer(keyOf(field.name, ''));
    const narrowable = valueCandidateNarrowing(field, kinds) !== null;
    if (whole?.complete || !narrowable) {
      const all = whole ?? (await this.ask(field, '', scope, signal));
      return {
        values: narrowValueCandidates(all.values, field, kinds, text),
        complete: all.complete,
        ...(all.hidesGroups ? { hidesGroups: true } : {}),
      };
    }
    return this.ask(field, text, scope, signal);
  }

  /**
   * The scope in force now. Answers asked under another are forgotten, so
   * whatever moved it — a host's condition, a board's fixed scope, a value
   * the host holds — the values are counted again rather than read from
   * before, whether or not anyone called `reset`.
   */
  private scoped(): FilterTree | null {
    const scope = this.scope();
    if (!dequal(scope, this.askedUnder)) {
      this.reset();
      this.askedUnder = scope;
    }
    return scope;
  }

  private async ask(
    field: FieldDefinition,
    text: string,
    scope: FilterTree | null,
    signal?: AbortSignal,
  ): Promise<ValueCandidates> {
    const key = keyOf(field.name, text);
    const known = this.readAnswer(key);
    if (known) return known;
    const { definition, kinds, limits, environment, source } = this.context;
    const config = withScopeFilter<AnalysisViewConfig>(
      valueCandidatesConfig(definition, field, kinds, text, limits),
      scope,
    );
    // Admitted like any analysis, so a definition that cannot take the
    // question — a ceiling below one row, a scope its fields refuse — is told
    // here rather than by the service.
    const issues = validateAnalysis(definition, config, kinds, { limits });
    if (hasError(issues))
      throw new Error(
        `The values of ${field.name} cannot be asked for: ${issues
          .filter(found => found.severity === 'error')
          .map(found => found.code)
          .join(', ')}`,
      );
    const query = compileAnalysis(definition, config, {
      kinds,
      context: {
        now: environment.now(),
        timeZone: environment.timeZone,
      },
      limits,
    });
    const generation = this.generation;
    const rows = await source
      .aggregate(query, { signal })
      .then(result => result.rows)
      .catch((error: unknown) => {
        // The editor says the values could not be read; the host hears why.
        if (!isCalledOff(error, signal))
          void this.context.queryFailed('candidates', error);
        throw error;
      });
    signal?.throwIfAborted();
    // Judge the probe limit by the definition the query was compiled with, and
    // mark groups hidden if either that definition or the one in force now
    // hides small groups: rows already counted while hiding stayed suppressed,
    // and a descriptor that landed meanwhile may have turned hiding on.
    const base = readValueCandidates(definition, config, rows, limits);
    const answer =
      this.context.definition.analysis?.hidesGroups === true &&
      !base.hidesGroups
        ? { ...base, complete: false, hidesGroups: true as const }
        : base;
    if (generation === this.generation) this.rememberAnswer(key, answer);
    return answer;
  }

  private readAnswer(key: string): ValueCandidates | undefined {
    const entry = this.answers.get(key);
    if (entry === undefined) return undefined;
    this.answers.delete(key);
    this.answers.set(key, entry);
    return entry;
  }

  private rememberAnswer(key: string, answer: ValueCandidates): void {
    if (this.answers.has(key)) this.answers.delete(key);
    else if (this.answers.size >= this.maxAnswers) {
      const oldest = this.answers.keys().next().value;
      if (oldest !== undefined) this.answers.delete(oldest);
    }
    this.answers.set(key, answer);
  }
}

function keyOf(field: string, text: string): string {
  return `${field}\u0000${text}`;
}
