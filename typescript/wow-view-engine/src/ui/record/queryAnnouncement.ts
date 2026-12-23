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

import type {
  RecordKanbanController,
  RecordTableController,
} from '../../react/index.js';
import type { MessageFormatters } from '../kit/MessagesProvider.js';
import { useCallback, useEffect, useRef } from 'react';
import { useAnnouncer, type OwnAnnouncer } from '../kit/Announcer.js';
import { hasFolded } from './RecordKanban.js';
import { resultCount } from './resultCount.js';

/**
 * What a query says about itself, or nothing at all.
 *
 * A record view answers with rows, and rows are the one thing a reader who
 * is not looking at the table never learns about: the toolbar, the pagination
 * and the empty state all change under a reader who is told none of it. The
 * sentences are the ones already on screen — the pagination's count and the
 * empty result's title — because a second wording for the same fact is a
 * second fact to reconcile.
 *
 * A failure says nothing here. `QueryStrip` draws it as an `error` status
 * strip, which is `role="alert"` and interrupts on its own; saying it twice
 * is the reader hearing the same failure from two directions. Nothing is
 * not silence kept over the last sentence, though: the region is emptied,
 * so 「running」 does not outlive the query (#3603).
 */
export function querySentence(
  table: RecordTableController,
  messages: MessageFormatters,
  /**
   * The empty result's title as the screen is drawing it — a host may put
   * the case in its own words ("no orders are waiting"). Said as heard,
   * because the two are one sentence and not two.
   */
  emptyTitle?: string,
): string | null {
  if (table.status === 'loading')
    return messages.label('label.status.querying');
  if (!table.hasResult || table.status === 'error') return null;
  if (table.rows.length === 0)
    return emptyTitle ?? messages.label('label.record.empty');
  // The number the reader asked about when the source gives one, and the
  // number that did arrive when it does not — the rule the pagination bar
  // reads by, so the bar and the announcement never disagree.
  const paging = table.paging;
  const count = resultCount(messages, paging, table.rows.length);
  // Which page, past the first: a page turned over the same total is
  // otherwise read back word for word as the page it left (R2-99). The
  // first goes unsaid, as every query that lands there would say it; turned
  // back to, it still differs from the page before. In the bar's words.
  if (paging?.mode !== 'paged' || paging.index <= 1) return count;
  const page =
    paging.pages === undefined
      ? messages.label('label.toolbar.page', { index: paging.index })
      : messages.label('label.toolbar.page-of', {
          index: paging.index,
          pages: paging.pages,
        });
  return messages.label('label.status.then', { first: count, then: page });
}

/**
 * Says each query out loud once: that one is running, and what came back.
 *
 * The sentence is derived rather than pushed from the controller, so a
 * re-render on any other account cannot repeat it — the effect speaks only
 * when the sentence itself is new. Which is also what makes a result that
 * matches the previous one exactly say nothing a second time: the
 * "running" sentence sits between two landings, so every query the reader
 * waited through is read back, and a render that changed nothing is not.
 *
 * `lead` says a sentence that leads the next result: a command's outcome,
 * said at once and kept, so the refresh the command asked for does not say
 * 「正在查询」 and then its count over it — a polite region is read for its
 * last words, and the outcome was the one worth hearing. The result that
 * lands next is said after it, in one sentence
 * (「发货 · SO-1003 已完成；共 4 条记录」).
 */
export function useQueryAnnouncement(
  table: RecordTableController,
  kanban: RecordKanbanController,
  messages: MessageFormatters,
  /** The host's own title of an empty result. */
  emptyTitle?: string,
): Pick<OwnAnnouncer, 'region' | 'say'> & { lead(sentence: string): void } {
  const { region, say, clear } = useAnnouncer('record-announcement');
  // As the screen titles it: a kanban with lanes folded leaves the host's out.
  const title =
    table.layout === 'kanban' && hasFolded(kanban) ? undefined : emptyTitle;
  const sentence = querySentence(table, messages, title);
  const said = useRef<string | null>(null);
  const held = useRef<string | null>(null);
  const loading = table.status === 'loading';
  useEffect(() => {
    if (sentence === said.current) return;
    said.current = sentence;
    const lead = held.current;
    if (lead === null) {
      if (sentence === null) clear();
      else say(sentence);
      return;
    }
    // The lead stays the last thing said while the refresh runs; a refresh
    // that failed says so on its own strip, and the lead is spent.
    if (loading) return;
    held.current = null;
    if (sentence === null) return;
    say(messages.label('label.status.then', { first: lead, then: sentence }));
  }, [say, clear, sentence, loading, messages]);
  const lead = useCallback(
    (outcome: string) => {
      held.current = outcome;
      say(outcome);
    },
    [say],
  );
  return { region, say, lead };
}
