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

import type { ReadFreshness } from '../../model/freshness.js';
import type { ViewListState } from '../../react/index.js';
import { useKindIssue } from './kinds.js';
import { useViewMessages } from './MessagesProvider.js';

export type NonCurrentFreshness = Exclude<ReadFreshness, 'current'>;

export function nonCurrentFreshness(
  freshness: ReadFreshness | undefined,
): NonCurrentFreshness | null {
  return freshness === 'behind' ||
    freshness === 'rebuilding' ||
    freshness === 'unknown'
    ? freshness
    : null;
}

/**
 * The words a view list's incomplete states carry — failed to load, stale or
 * unverified store freshness, or cut short at the store's page limit — plus
 * the action that reads it again.
 *
 * One rule shared by the open sidebar (`ViewList`), the folded switcher menu
 * (`ViewSwitcher`), the view manager (`ViewManager`), and the empty work area
 * (`NoViews`), so a list that is short, stale, or unreadable says the same
 * sentences whichever face is on screen.
 */
export interface ViewListStatusText {
  /** Why the list could not be read, in the issue's own words; null when healthy. */
  error: string | null;
  /** Heading for an empty work area whose list failed (`label.view.list-failed`). */
  failedTitle: string;
  /** Notice that the store returned only the first `cut` views; null when whole. */
  cut: string | null;
  /** Notice that the view store's snapshots are rebuilding, behind, or unknown; null when current or unreported. */
  freshness: string | null;
  /** Non-current freshness level matching `freshness`, or null when current or unreported. */
  freshnessLevel: NonCurrentFreshness | null;
  /** Label for the action that asks the store for the list again (`label.manage.reload`). */
  reload: string;
}

export function useViewListStatus(
  list: Pick<ViewListState, 'error' | 'cut' | 'freshness'>,
): ViewListStatusText {
  const messages = useViewMessages();
  const ownWord = useKindIssue();
  const freshnessLevel = nonCurrentFreshness(list.freshness);
  return {
    error: list.error ? messages.issue(ownWord(list.error)) : null,
    failedTitle: messages.label('label.view.list-failed'),
    cut:
      list.cut !== undefined
        ? messages.label('label.view.list-cut', { limit: list.cut })
        : null,
    freshness:
      freshnessLevel !== null
        ? messages.label(`label.view.list-freshness.${freshnessLevel}`)
        : null,
    freshnessLevel,
    reload: messages.label('label.manage.reload'),
  };
}
