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

import type { ReactNode } from 'react';
import { cn } from 'cn';
import type { Issue, ViewKind } from '../../model/index.js';
import type { WorkbenchController } from '../../react/index.js';
import { AlertTitle } from '../components/alert.js';
import { Button } from '../components/button.js';
import { LineAlert } from '../kit/alerts.js';
import { drawnIssues } from '../../runtime/drawnIssues.js';
import { useKindIssue } from '../kit/kinds.js';
import { SPACE } from '../kit/layout.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { boardErrorTitle, ofAnotherBoard, saidByBoard } from './panelsToFix.js';
import {
  ErrorStrip,
  NoteStrip,
  StatusStrip,
  WarningStrip,
} from '../kit/StatusStrip.js';
import type { WorkbenchShellProps } from './WorkbenchShell.js';
import { useUnavailable } from '../../react/useUnavailable.js';
import { useAddressSyncStatus } from './viewAddress.js';
import { nonCurrentFreshness } from '../kit/viewListStatus.js';

interface StatusLineProps extends Pick<
  WorkbenchShellProps,
  'warnings' | 'besideResult' | 'nameIssue'
> {
  /** The way out of an error, already resolved against the editor's fold. */
  errorAction?: ReactNode;
  /** The filter's unmarked findings, the definition's and the list's. */
  workbench: WorkbenchController;
  /** The open view, whose findings and result are the rest of it. */
  state: NonNullable<WorkbenchController['state']>;
  /** The kind on screen, which names the error strip's title. */
  kind: ViewKind | undefined;
  /**
   * Whether the condition editor is off screen — folded away, or not drawn
   * at all — so no pill shows the findings marked on it.
   */
  conditionsHidden?: boolean;
  /** Unfolds the condition editor; left out where there is none to show. */
  onShowConditions?(): void;
}

/**
 * The status line (′): what the view reports about itself, under the
 * title bar and only when there is something to say — a config that will
 * not run, a warning that does not block. The last write's outcome is the
 * title bar's own line above. `empty:hidden` keeps the row out of the flow
 * when every strip rendered nothing, so the ruler's 16px does not stack
 * twice.
 */
export function StatusLine({
  workbench,
  state,
  kind,
  warnings,
  errorAction,
  besideResult,
  nameIssue: named = sayAsIs,
  conditionsHidden = false,
  onShowConditions,
}: StatusLineProps) {
  const messages = useViewMessages();
  // Said of the thing open as its kind says it: on a board, 仪表盘 (Q34).
  const ownWord = useKindIssue();
  const nameIssue = (found: Issue) => ownWord(named(found));
  const { filter, list, opened } = workbench;
  const openFreshness = nonCurrentFreshness(opened.freshness);
  const addressSync = useAddressSyncStatus();
  // What the view and its result say, judged for what is on screen
  // (`drawnIssues`), less what the kind says beside the result.
  const said = drawnIssues(state).filter(
    found => !besideResult?.includes(found.code),
  );
  // What the source no longer offers, with the press that takes it out
  // (capabilities.md Q2); each finding is still said where it is, on its
  // pill or in the strip below.
  const unavailable = useUnavailable(workbench.runtime);
  // What stops the query on a pill nobody can see: a view opened folded —
  // a drilled one, a saved one — whose conditions will not run said
  // nothing at all, and its page was a title over an empty body. A
  // rejection is the service's answer and blocks nothing; the query strip
  // says it.
  //
  // What the source no longer offers is said once, by the strip above that
  // can take it out: a second strip over the same condition read as two
  // problems, and its 「（1 项）」 beside 「还有 1 项」 as three (second
  // review R1-P1-5).
  const offered = (found: Issue) =>
    !unavailable?.issues.some(
      gone => messages.issue(gone) === messages.issue(found),
    );
  const onHiddenPills = conditionsHidden
    ? filter.issues.filter(
        found =>
          found.severity === 'error' &&
          found.path[0] === 'children' &&
          !found.code.startsWith('runtime.query.failed.') &&
          !filter.unmarked.includes(found) &&
          offered(found),
      )
    : [];
  // The definition's own findings beside the view's: an error in the
  // definition was reported to `onIssue` and to nobody on screen (F-05). A
  // view with no condition on a source that wants one is not broken: the
  // table says so as its own empty state (Q3), not as something to fix.
  //
  // Except what the open board says itself: the definition that declares it
  // found its panels' errors too, at `['views', n, 'config', 'panels', m]`,
  // and the board reports each at `['panels', m]` by the names a reader
  // sees (「状态」, 「等于」) — said twice, once in the config's own keys.
  //
  // And what is about another board the definition declares: its panels,
  // its filters and its grid are that board's to say when it is open, and
  // over this one they named no trouble of it — worse, they headed a board
  // that runs 「这个仪表盘要先修正才能运行」 (#3779 re-review).
  const board = kind === 'dashboard' ? workbench.declaredAt : null;
  const definitionIssues =
    kind === 'dashboard'
      ? workbench.definitionIssues.filter(
          found => !ofAnotherBoard(found, board),
        )
      : workbench.definitionIssues;
  const errors = [
    ...filter.unmarked
      .filter(
        found => found.code !== 'record.filter.required' && offered(found),
      )
      .map(nameIssue),
    ...definitionIssues
      .filter(found => !saidByBoard(found, board))
      .map(ownWord),
  ];
  const showConditions = (
    <Button
      data-slot="show-conditions"
      variant="outline"
      size="sm"
      onClick={onShowConditions}
    >
      {messages.label('label.view.show-conditions')}
    </Button>
  );
  return (
    <div
      data-slot="status-line"
      className={cn('fve:flex fve:flex-col fve:empty:hidden', SPACE.ROWS)}
    >
      {unavailable && (
        <StatusStrip
          tone="error"
          title={messages.label('label.view.unavailable')}
          // What it would take out, in words: the pills mark only the
          // conditions, and only while the editor is open — a sort the
          // source cannot take is said nowhere else on screen.
          details={unavailable.issues.map(found =>
            messages.issue(nameIssue(found)),
          )}
          action={
            <>
              <Button
                data-slot="remove-unavailable"
                variant="outline"
                size="sm"
                onClick={unavailable.remove}
              >
                {messages.label('label.view.remove-unavailable')}
              </Button>
              {conditionsHidden && onShowConditions && showConditions}
            </>
          }
        />
      )}
      {onHiddenPills.length > 0 && (
        <StatusStrip
          tone="error"
          title={messages.label('label.view.conditions-to-fix', {
            count: onHiddenPills.length,
          })}
          details={onHiddenPills.map(found => messages.issue(nameIssue(found)))}
          action={onShowConditions && showConditions}
        />
      )}
      <ErrorStrip
        issues={errors}
        // On a board whose only trouble is its panels, the line says so of
        // the panels: they are out, and the rest of the board draws.
        title={
          kind === 'dashboard'
            ? boardErrorTitle(errors, messages, board)
            : undefined
        }
        action={errorAction}
      />
      {/* Warnings block nothing — the result below is the real one —
        so they sit under the errors and never replace it. Failed
        preferences are one: the list still works, in the server's
        order, so it is said as a warning and said once. */}
      <WarningStrip
        issues={[
          ...(warnings ?? said).map(nameIssue),
          ...definitionIssues.map(ownWord),
          ...(list.preferences.error
            ? [
                {
                  ...ownWord(list.preferences.error),
                  severity: 'warning' as const,
                },
              ]
            : []),
        ]}
      />
      {openFreshness && (
        <LineAlert
          tone="warning"
          data-slot="view-open-freshness"
          data-freshness={openFreshness}
        >
          <AlertTitle>
            {messages.label(`label.view.open-freshness.${openFreshness}`)}
          </AlertTitle>
        </LineAlert>
      )}
      {addressSync.omittedFromAddress && (
        <LineAlert tone="warning" data-slot="address-filter-omitted">
          <AlertTitle>
            {messages.label('label.header.address-filters-omitted')}
          </AlertTitle>
        </LineAlert>
      )}
      {addressSync.droppedAddressInput && (
        <LineAlert tone="warning" data-slot="address-filter-ignored">
          <AlertTitle>
            {messages.label('label.header.address-filters-ignored')}
          </AlertTitle>
        </LineAlert>
      )}
      {/* What is true of the answer and nothing is wrong with, under the
          warnings and quieter than them (`note`). */}
      <NoteStrip issues={said.map(nameIssue)} />
    </div>
  );
}

function sayAsIs(issue: Issue): Issue {
  return issue;
}
