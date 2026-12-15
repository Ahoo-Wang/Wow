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

import {
  ClockIcon,
  FileQuestionMarkIcon,
  LockIcon,
  RotateCcwIcon,
} from 'lucide-react';
import type { Issue } from '../../model/index.js';
import { Button } from '../components/button.js';
import {
  Empty,
  EmptyContent,
  EmptyDescription,
  EmptyHeader,
  EmptyMedia,
  EmptyTitle,
} from '../components/empty.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { useKindIssue, useKindWord } from '../kit/kinds.js';

/** The store's or dataset's answer that the reader may not open the view (403). */
const FORBIDDEN_CODES: ReadonlySet<string> = new Set([
  'view.open.failed.forbidden',
  'runtime.query.forbidden',
]);

/** Temporarily unavailable / provisional dataset (409). */
const UNAVAILABLE_CODE = 'runtime.dataset.unavailable';

/**
 * What a surface shows when the chosen view cannot be opened: the reason,
 * and the ways on — trying again, where the failure may pass
 * (`retryableOpen`), and the default. The workbenches' main column and both
 * embeds draw it, so a view a reader cannot open looks the same wherever it
 * is (second review R2-80).
 *
 * Neutral, not destructive: nothing broke, the view is simply not
 * available here. A view the reader has no right to wears a lock with no
 * retry button; a temporarily unavailable/provisional dataset (409) wears a
 * clock icon with a retry button; the reason is said by its code
 * (`data-issue`) and semantic boundary (`data-boundary`).
 */
export function Unopenable({
  issue,
  onRetry,
  onDefault,
}: {
  issue: Issue;
  onRetry?(): void;
  onDefault?(): void;
}) {
  const messages = useViewMessages();
  const word = useKindWord();
  const ownWord = useKindIssue();
  const forbidden = FORBIDDEN_CODES.has(issue.code);
  const unavailable = issue.code === UNAVAILABLE_CODE;
  const boundary = forbidden
    ? 'forbidden'
    : unavailable
      ? 'unavailable'
      : undefined;
  const retry = forbidden ? undefined : onRetry;
  return (
    <Empty
      role="alert"
      data-slot="view-unopenable"
      data-issue={issue.code}
      data-boundary={boundary}
    >
      <EmptyHeader>
        <EmptyMedia variant="icon">
          {forbidden ? (
            <LockIcon />
          ) : unavailable ? (
            <ClockIcon />
          ) : (
            <FileQuestionMarkIcon />
          )}
        </EmptyMedia>
        <EmptyTitle>{messages.label(word('label.view.unopenable'))}</EmptyTitle>
        <EmptyDescription>{messages.issue(ownWord(issue))}</EmptyDescription>
      </EmptyHeader>
      {(retry || onDefault) && (
        <EmptyContent>
          <div className="fve:flex fve:flex-wrap fve:justify-center fve:gap-2">
            {retry && (
              <Button
                variant="outline"
                size="sm"
                data-slot="view-open-retry"
                onClick={retry}
              >
                <RotateCcwIcon data-icon="inline-start" />
                {messages.label('label.view.open-retry')}
              </Button>
            )}
            {onDefault && (
              <Button variant="outline" size="sm" onClick={onDefault}>
                {messages.label(word('label.view.open-default'))}
              </Button>
            )}
          </div>
        </EmptyContent>
      )}
    </Empty>
  );
}
