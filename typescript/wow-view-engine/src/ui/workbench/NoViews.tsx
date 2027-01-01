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

import { LayersIcon, RefreshCwIcon } from 'lucide-react';
import type { Issue, ReadFreshness } from '../../model/index.js';
import { Button } from '../components/button.js';
import { NewViewControl, type NewViewCommand } from './NewView.js';
import {
  Empty,
  EmptyContent,
  EmptyDescription,
  EmptyHeader,
  EmptyMedia,
  EmptyTitle,
} from '../components/empty.js';
import { TONE_ICON } from '../kit/alerts.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { useKindWord } from '../kit/kinds.js';
import { useViewListStatus } from '../kit/viewListStatus.js';

/**
 * The work area when the definition has no view of this kind to open.
 *
 * It used to be nothing at all — a title bar with no title, a body with no
 * body — which read as a page that had failed to load rather than as a page
 * with nothing in it yet. **This is the one place the state is stated in
 * full** (user, 2026-09-22): the sentence, why or what next, and the button.
 * The sidebar used to draw the same three things forty pixels under its own
 * `+`; it now says one quiet line where the list would be, and the offer is
 * here, because this is the room the view will fill. Both still press the
 * same `create` command. Without that command the state is the sentence
 * alone (D4): a reader who may not create is told there is nothing, not told
 * to make something.
 *
 * When the list failed to load, this screen does not claim there are no
 * views: the title states the failure, the description gives the store's own
 * reason, and reloading the list stands beside the offer to create one.
 */
export function NoViews({
  error,
  freshness,
  onRetry,
  create,
}: {
  /** Why the list could not be loaded; null/undefined when the list was read and is empty. */
  error?: Issue | null;
  /** View-store read freshness of the empty list, when reported. */
  freshness?: ReadFreshness;
  /** Reads the list again after loading failed. */
  onRetry?(): void;
  /** Makes a view; absent when none may be made here (D4). */
  create?: NewViewCommand;
}) {
  const messages = useViewMessages();
  const word = useKindWord();
  const status = useViewListStatus({
    error: error ?? null,
    ...(freshness === undefined ? {} : { freshness }),
  });
  const failed = status.error !== null;
  const stale = !failed && status.freshness !== null;
  const retry = failed && onRetry ? onRetry : undefined;
  const description = failed
    ? status.error
    : stale
      ? status.freshness
      : create
        ? messages.label('label.view.none-hint')
        : null;
  const FailedIcon = TONE_ICON.warning;
  return (
    <Empty
      data-slot="view-none"
      {...(stale && freshness ? { 'data-freshness': freshness } : {})}
    >
      <EmptyHeader>
        <EmptyMedia variant="icon">
          {failed || stale ? <FailedIcon /> : <LayersIcon />}
        </EmptyMedia>
        <EmptyTitle>
          {failed
            ? status.failedTitle
            : messages.label(word('label.view.none'))}
        </EmptyTitle>
        {description && <EmptyDescription>{description}</EmptyDescription>}
      </EmptyHeader>
      {(retry || create) && (
        <EmptyContent>
          <div className="fve:flex fve:flex-wrap fve:justify-center fve:gap-2">
            {retry && (
              <Button variant="outline" size="sm" onClick={retry}>
                <RefreshCwIcon data-icon="inline-start" />
                {status.reload}
              </Button>
            )}
            {create && (
              <NewViewControl
                command={create}
                trigger={props => (
                  <Button variant="outline" size="sm" {...props}>
                    {messages.label(word('label.view.new'))}
                  </Button>
                )}
              />
            )}
          </div>
        </EmptyContent>
      )}
    </Empty>
  );
}
