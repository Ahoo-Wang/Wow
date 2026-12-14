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

import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { FieldOption } from '../../../model/index.js';
import type { OptionSource } from '../../../runtime/index.js';

/** How long typing may pause before the source is asked. */
const SEARCH_DEBOUNCE_MS = 250;

interface CandidateState {
  /** `idle` until the first search is asked for; `failed` keeps the last page. */
  status: 'idle' | 'loading' | 'success' | 'failed';
  items: FieldOption[];
  /** Where the next page starts, or `null` when this was the last. */
  nextCursor: string | null;
  /** True while a further page is on its way. */
  loadingMore: boolean;
}

type ListedState = Omit<CandidateState, 'loadingMore'>;

interface LoadingMoreTag {
  controller: AbortController;
  source: OptionSource;
  query: string;
  active: boolean;
  attempt: number;
}

const IDLE: ListedState = {
  status: 'idle',
  items: [],
  nextCursor: null,
};

/**
 * The candidates a `reference` editor offers, searched from its source.
 *
 * Nothing is asked until the list is opened, and a search is asked only once
 * typing has paused: a pill on a saved view must not cost a request per
 * render, and a source must not be asked once per keystroke. Every request
 * carries an `AbortSignal`, and a query that changes under a request aborts
 * it — the source is told, and its answer, if it still arrives, is dropped.
 * A page that fails keeps what was already listed and says so, with a retry.
 */
export function useCandidates(
  source: OptionSource | null | undefined,
  query: string,
  active: boolean,
): { state: CandidateState; more(): void; retry(): void } {
  const [listed, setListed] = useState<ListedState>(IDLE);
  const [loadingMoreTag, setLoadingMoreTag] = useState<LoadingMoreTag | null>(
    null,
  );
  const [attempt, setAttempt] = useState(0);
  const inFlight = useRef<AbortController | null>(null);
  // The source and query the listed page (and its `nextCursor`) belong to, so
  // `more` never sends a new query with the previous query's cursor (#8733).
  const listedFor = useRef<{ source: OptionSource; query: string } | null>(
    null,
  );

  useEffect(() => {
    if (!source || !active) return;
    const controller = new AbortController();
    const timer = setTimeout(() => {
      inFlight.current?.abort();
      inFlight.current = controller;
      setListed(current => ({ ...current, status: 'loading' }));
      source.search({ query }, { signal: controller.signal }).then(
        page => {
          if (controller.signal.aborted) return;
          listedFor.current = { source, query };
          setLoadingMoreTag(null);
          setListed({
            status: 'success',
            items: page.items,
            nextCursor: page.nextCursor,
          });
        },
        () => {
          if (controller.signal.aborted) return;
          setLoadingMoreTag(null);
          setListed(current => ({ ...current, status: 'failed' }));
        },
      );
    }, SEARCH_DEBOUNCE_MS);
    return () => {
      clearTimeout(timer);
      controller.abort();
      // Abort any load-more request in flight for this query/source as soon as
      // the query, source, active state or attempt changes (#8733).
      inFlight.current?.abort();
      inFlight.current = null;
    };
  }, [source, query, active, attempt]);

  const loadingMore =
    loadingMoreTag !== null &&
    !loadingMoreTag.controller.signal.aborted &&
    loadingMoreTag.source === source &&
    loadingMoreTag.query === query &&
    loadingMoreTag.active === active &&
    loadingMoreTag.attempt === attempt;

  const more = useCallback(() => {
    const cursor = listed.nextCursor;
    if (
      !source ||
      !active ||
      cursor === null ||
      loadingMore ||
      listedFor.current?.source !== source ||
      listedFor.current?.query !== query
    )
      return;
    const controller = new AbortController();
    inFlight.current?.abort();
    inFlight.current = controller;
    setLoadingMoreTag({ controller, source, query, active, attempt });
    source.search({ query, cursor }, { signal: controller.signal }).then(
      page => {
        if (controller.signal.aborted) return;
        setLoadingMoreTag(null);
        setListed(current => ({
          status: 'success',
          items: [...current.items, ...page.items],
          nextCursor: page.nextCursor,
        }));
      },
      () => {
        if (controller.signal.aborted) return;
        setLoadingMoreTag(null);
        setListed(current => ({ ...current, status: 'failed' }));
      },
    );
  }, [source, query, active, attempt, listed.nextCursor, loadingMore]);

  const retry = useCallback(() => setAttempt(count => count + 1), []);
  const state = useMemo<CandidateState>(
    () => ({ ...listed, loadingMore }),
    [listed, loadingMore],
  );

  return { state, more, retry };
}
