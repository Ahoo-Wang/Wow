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

import { SigmaIcon } from 'lucide-react';
import type { ChartData } from '../../analysis/index.js';
import { viewOf } from '../charts/familyViews.js';
import { Button } from '../components/button.js';
import {
  Empty,
  EmptyContent,
  EmptyDescription,
  EmptyHeader,
  EmptyMedia,
  EmptyTitle,
} from '../components/empty.js';
import { TableCell, TableRow } from '../components/table.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import type { MessageKey } from '../kit/messages.js';
import type { EmptyWayOut } from '../record/emptyWayOut.js';

interface AnalysisEmptyProps {
  /**
   * Which way out the query that matched no group has (`emptyWayOut`, the
   * record view's own rule). Left out — a table drawn on its own, a
   * dashboard panel — the state is the sentence alone: there is no editor
   * beside it to send the reader to.
   */
  wayOut?: EmptyWayOut;
  /** The one way out; without it the state is a sentence and nothing more. */
  onAction?(): void;
  /**
   * The source leaves out the groups of few records
   * (`AnalysisProjection.hidesGroups`), so no row does not say that there
   * were no records: the state says that instead, and gives no reason.
   */
  hidesGroups?: boolean;
}

/**
 * An aggregation that matched no group, said once for both layouts.
 *
 * The table drew this sentence and the chart drew an empty pair of axes — a
 * drawing of nothing, which reads as a chart that failed rather than as a
 * range nothing fell into. The layouts answer the same question, so they say
 * the same sentence, and it says what happened to the *range* rather than to
 * the analysis: 「没有符合条件的组」, not "nothing to aggregate".
 *
 * Inside the workbench it also says what to do next, exactly as the record
 * view's empty result does (`record/EmptyResult.tsx`) and chosen by the same
 * rule: back to a saved view's own conditions when the reader added to
 * them, clear the conditions of a view never saved, and a saved view asking
 * what it was saved to ask opens the tray — where the range is — to ask
 * something else. A dead end with no way off it left the reader hunting for
 * the control that caused it, on a tray that is folded away more often than
 * not. One action, never two.
 *
 * With **no condition in force** there is no way out, and it offers none
 * (the user's ruling on #1800): the range is already every record, so
 * nothing the tray can do produces a group, and a 「设定范围」 that only
 * narrows an empty range further is a button that leads nowhere. The title
 * and the one-line reason are the whole of it — 「范围里没有记录可以分组」.
 * The record view differs here on purpose: there, adding a condition is at
 * least a question somebody might want to ask of the rows that arrive.
 */
export function AnalysisEmpty({
  wayOut,
  onAction,
  hidesGroups = false,
}: AnalysisEmptyProps = {}) {
  const messages = useViewMessages();
  return (
    <Empty data-slot="analysis-empty" data-way-out={wayOut}>
      <EmptyHeader>
        <EmptyMedia variant="icon">
          <SigmaIcon />
        </EmptyMedia>
        <EmptyTitle>
          {messages.label(
            hidesGroups
              ? 'label.analysis.empty-hidden'
              : 'label.analysis.empty',
          )}
        </EmptyTitle>
        {wayOut && !hidesGroups && (
          <EmptyDescription>{messages.label(HINT[wayOut])}</EmptyDescription>
        )}
      </EmptyHeader>
      {wayOut && wayOut !== 'add' && onAction && (
        <EmptyContent>
          <Button variant="outline" size="sm" onClick={onAction}>
            {messages.label(ACTION[wayOut])}
          </Button>
        </EmptyContent>
      )}
    </Empty>
  );
}

/**
 * The body of a table whose every group the source left out, above the totals
 * it stays for (`tableIsEmpty`): the empty state's sentence, as its one row.
 */
export function GroupsHidden({ span }: { span: number }) {
  const messages = useViewMessages();
  return (
    <TableRow data-slot="groups-hidden">
      <TableCell
        colSpan={span}
        className="fve:text-center fve:whitespace-normal"
      >
        {messages.label('label.analysis.empty-hidden')}
      </TableCell>
    </TableRow>
  );
}

/**
 * A result whose every group was left out of a pie for want of a number
 * (#7900) or for a number not above zero (#9933): there were groups, so the empty state's 「没有符合条件的组」 would
 * be false, and a pie of no slice is no drawing. It says what the pie's own
 * note over its legend says, and offers no way out: the range is not what
 * left the pie empty.
 */
export function AnalysisUnmeasured({
  count = 0,
  notAboveZero = 0,
  message,
}:
  | { count: number; notAboveZero?: number; message?: never }
  | { message: string; count?: never; notAboveZero?: never }) {
  const messages = useViewMessages();
  const said =
    message !== undefined
      ? [message]
      : [
          ...(count > 0
            ? [messages.label('label.chart.pie.omitted', { count })]
            : []),
          ...(notAboveZero > 0
            ? [
                messages.label('label.chart.pie.not-above-zero', {
                  count: notAboveZero,
                }),
              ]
            : []),
        ];
  return (
    <Empty data-slot="analysis-unmeasured">
      <EmptyHeader>
        <EmptyMedia variant="icon">
          <SigmaIcon />
        </EmptyMedia>
        <EmptyTitle>{said[0]}</EmptyTitle>
        {said[1] !== undefined && (
          <EmptyDescription>{said[1]}</EmptyDescription>
        )}
      </EmptyHeader>
    </Empty>
  );
}

/**
 * What the sentence under the title says: the conditions left nothing to
 * group, the saved view itself has nothing right now, or the range — every
 * record, with no condition in force — holds nothing to group. The same three readings the record view gives, in the words of a
 * result counted in groups.
 */
const HINT: Record<EmptyWayOut, MessageKey> = {
  restore: 'label.analysis.empty-hint',
  clear: 'label.analysis.empty-hint',
  edit: 'label.analysis.empty-view',
  add: 'label.analysis.empty-none',
};

/** The one way out, where there is one: none with no condition in force. */
const ACTION: Record<Exclude<EmptyWayOut, 'add'>, MessageKey> = {
  restore: 'label.analysis.empty-restore',
  clear: 'label.analysis.empty-clear',
  edit: 'label.analysis.empty-edit',
};

/**
 * Whether a chart of a result with no groups is the empty state rather than
 * a drawing. Every family that draws a mark per group has nothing to draw,
 * and drew a drawing of nothing instead — a pie a grey ring beside a legend
 * that named only the measure, a bar chart a pair of bare axes. The metric
 * card and the gauge read one number, and a missing one is their 「—」: a
 * board's count of zero records is an answer, not an empty range.
 */
export function emptyWithoutGroups(chart: ChartData): boolean {
  return viewOf(chart).emptyWithoutGroups;
}
