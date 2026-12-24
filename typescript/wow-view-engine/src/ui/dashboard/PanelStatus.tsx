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

/**
 * The inline status faces a data panel wears inside its body: a failed
 * query with no earlier rows behind it, the first-load skeleton, and why a
 * press on one of its groups opened or changed nothing (#10575).
 */

import { XIcon } from 'lucide-react';
import type { Issue } from '../../model/index.js';
import { isForbiddenQuery } from '../../runtime/failure/queryFailure.js';
import {
  AlertAction,
  AlertDescription,
  AlertTitle,
} from '../components/alert.js';
import { Button } from '../components/button.js';
import { Skeleton } from '../components/skeleton.js';
import { LineAlert } from '../kit/alerts.js';
import { IconButton } from '../kit/IconButton.js';
import { useViewMessages } from '../kit/MessagesProvider.js';

/**
 * Why a press on a panel's group opened or changed nothing (#10575), shown
 * where the press was made without needing a pointer over anything. Not a
 * live region of its own: the board's one announcer (`press.say`) says it
 * once, never twice.
 */
export function PressRefusal({
  message,
  onDismiss,
}: {
  message: string;
  onDismiss: (body: HTMLElement | null) => void;
}) {
  const messages = useViewMessages();
  return (
    <LineAlert
      tone="warning"
      data-slot="panel-press-refusal"
      // Said once by the board's live region (`press.say`), not twice.
      role={undefined}
    >
      <AlertTitle>{message}</AlertTitle>
      <AlertAction>
        <IconButton
          data-slot="panel-press-refusal-dismiss"
          label={messages.label('label.filters.dismiss')}
          variant="ghost"
          size="icon-xs"
          onClick={event =>
            onDismiss(
              event.currentTarget.closest<HTMLElement>('[data-panel-body]'),
            )
          }
        >
          <XIcon />
        </IconButton>
      </AlertAction>
    </LineAlert>
  );
}

/**
 * One panel's failed query with no earlier result behind it: reported as a
 * compact per-panel error bar (UI-24, #9287) while the other panels keep
 * running, with a single-panel retry rather than repeating full-body error
 * dialogs across the board. A panel whose source refused the reader says so
 * in the warning tone and offers no retry.
 */
export function PanelFailed({
  error,
  onRetry,
}: {
  error: Issue | undefined;
  onRetry?: () => void;
}) {
  const messages = useViewMessages();
  // The source refused the reader: the permission state, with no retry to
  // press into the same refusal.
  const forbidden = isForbiddenQuery(error);
  const title = messages.label(
    forbidden ? 'label.query.forbidden' : 'label.query.failed',
  );
  const detail = error ? messages.issue(error) : undefined;
  return (
    <LineAlert
      tone={forbidden ? 'warning' : 'error'}
      data-slot="panel-failed"
      data-forbidden={forbidden || undefined}
    >
      <AlertTitle>{title}</AlertTitle>
      {onRetry && !forbidden && (
        <AlertAction>
          <Button variant="outline" size="xs" onClick={onRetry}>
            {messages.label('label.query.retry')}
          </Button>
        </AlertAction>
      )}
      {detail !== undefined && detail !== title && (
        <AlertDescription className="fve:w-full">{detail}</AlertDescription>
      )}
    </LineAlert>
  );
}

/**
 * A panel whose first answer is on its way (U-13): the skeleton for the
 * eye, and for a reader who reaches the panel's body a word saying so and
 * the body marked busy. Not a live region: a board opens a dozen panels at
 * once, and a dozen voices saying 「加载中」 is the noise the board's one
 * region is there to prevent.
 */
export function PanelLoading() {
  const messages = useViewMessages();
  return (
    <div data-slot="panel-loading" aria-busy="true">
      <span className="fve:sr-only">
        {messages.label('label.status.loading')}
      </span>
      <Skeleton aria-hidden="true" className="fve:h-24 fve:w-full" />
    </div>
  );
}
