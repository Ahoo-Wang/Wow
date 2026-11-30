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

import { useMemo, useRef } from 'react';
import { cn } from 'cn';
import type {
  RecordColumnView,
  SummaryCell,
  SummaryRow,
} from '../../record/index.js';
import { summaryFunctionKey } from '../kit/display.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { Tooltip, TooltipTrigger } from '../components/tooltip.js';
import { TooltipContent } from '../kit/popups.js';
import { useSurfaceDisplay } from '../kit/ViewSurface.js';
import { TableCell, TableFooter, TableRow } from '../components/table.js';
import {
  ACTION_CELL,
  CLIPPED_CELL,
  columnWidth,
  type TablePins,
} from './columns.js';
import { BAND_ROW, stickyBand, stickyCell } from './sticky.js';
import { FillerCell } from './Filler.js';
import { TEXT_UI } from '../kit/layout.js';
import { summaryText } from './summaryText.js';
import {
  hintCaptions,
  hintHost,
  offscreenHint,
  SELECT_HOST,
  type HintCaption,
  type HintHost,
  type OffscreenHint,
} from './offscreenSummaries.js';
import {
  revealCell,
  SUMMARY_READING,
  useOffscreenColumns,
} from './useOffscreenColumns.js';
import { OffscreenSummary } from './OffscreenSummary.js';

/**
 * The quiet half of a summary row — the scope, and each function's name.
 *
 * The colour is `--_fve-quiet-foreground` in `styles.css`, where the reason it
 * is a dimmed foreground rather than `muted-foreground` is written down and
 * where a host can move it: small grey-on-grey text is exactly where a
 * palette meant for one background fails on another.
 */
const QUIET = `fve:text-quiet-foreground fve:block fve:font-normal ${TEXT_UI}`;

interface SummaryRowsProps {
  /**
   * One row per scope, in reading order: the rows on screen first, then
   * everything the conditions match. One alone is the page, which is what is
   * left when the totals query fails.
   */
  rows: readonly SummaryRow[];
  columns: readonly RecordColumnView[];
  selectable: boolean;
  /** Whether the rows carry an action column the footer has to match. */
  actions: boolean;
  /** What is held against the edges, the cap's answer included. */
  pins: TablePins;
}

/**
 * The summary rows: this page, and every record the conditions match.
 *
 * Their scope is part of the number, not a detail. A `total` comes from its
 * own aggregation over everything the conditions select, while a `page` is
 * the visible rows added up; an average over twenty rows presented as the
 * average over forty thousand is the one mistake these rows could make, so
 * each says which it is in a label cell of its own rather than sharing one.
 * They are shown together because the answer to "is this page representative"
 * is the other row, and putting them side by side is the whole point.
 */
export function SummaryRows({
  rows,
  columns,
  selectable,
  actions,
  pins,
}: SummaryRowsProps) {
  const footer = useRef<HTMLTableSectionElement>(null);
  // Which summarised columns the reader cannot see, and where the row says
  // so: the cell with the most room at the left end (D51).
  const offscreen = useOffscreenColumns(footer, rows, columns, pins);
  const host = useMemo(() => {
    const summarised = new Set(
      rows.flatMap(row => row.cells.map(cell => cell.field)),
    );
    return hintHost(columns, selectable, pins, summarised);
  }, [rows, columns, selectable, pins]);
  const hints = rows.map(row => offscreenHint(row, columns, offscreen));
  const captions = hintCaptions(hints);
  return (
    // A layer of its own: opaque muted, so the summaries separate from the
    // rows above without looking like two more records, and pinned to the
    // foot of the scroll area — the numbers under a long page are the reason
    // the page is being read, and the sideways scrollbar belongs under them
    // rather than between them and the rows. The grey comes from
    // `stickyBand` rather than a `bg-muted` of its own, because the header
    // wears the same one and the two of them being equal is what brackets
    // the rows (P-21).
    <TableFooter
      ref={footer}
      data-slot="record-summaries"
      {...stickyBand('bottom')}
    >
      {rows.map((row, index) => (
        <SummaryLine
          key={row.over}
          row={row}
          columns={columns}
          selectable={selectable}
          actions={actions}
          pins={pins}
          host={host}
          hint={hints[index]}
          caption={captions[index]}
        />
      ))}
    </TableFooter>
  );
}

function SummaryLine({
  row,
  columns,
  selectable,
  actions,
  pins,
  host,
  hint,
  caption,
}: Omit<SummaryRowsProps, 'rows'> & {
  row: SummaryRow;
  host: HintHost | null;
  hint: OffscreenHint | null;
  caption: HintCaption;
}) {
  const messages = useViewMessages();
  const line = useRef<HTMLTableRowElement>(null);
  // A field may carry several functions — `amount` summed and averaged — and
  // the kernel projects a cell for each, so they are grouped rather than
  // keyed, which would keep only the last one configured.
  const byField = new Map<string, SummaryCell[]>();
  for (const cell of row.cells)
    byField.set(cell.field, [...(byField.get(cell.field) ?? []), cell]);

  // The scope rides in the selection column when there is one; without it
  // there is no spare cell, so it labels the first column from above rather
  // than taking a column's place and hiding whatever that column summarises.
  // A table with no columns has nothing to summarise on screen either, so the
  // row is simply empty and `data-scope` carries the scope on its own.
  const scope = (
    <span
      data-slot="summary-scope"
      // A label for the line rather than a number in it: quiet, small and
      // unemphasised where the cells beside it are the footer's own medium.
      // Quiet is a dimmed foreground rather than `muted-foreground`, which
      // is toned for the background and misses 4.5:1 on the muted layer.
      className={QUIET}
    >
      {messages.label(`label.summary.scope.${row.over}`)}
    </span>
  );

  // The hint, in the cell it was given: the scope rides inside it where
  // the two share one cell. Each row names its own number and scrolls to
  // its own cell, then hands focus to it — the button goes away once
  // everything it named is in view, and focus must not go with it.
  const hintIn = (at: string, scoped: boolean) => {
    if (!hint || host?.at !== at) return scoped ? scope : null;
    return (
      <OffscreenSummary
        hint={hint}
        scope={row.over}
        withScope={host.withScope}
        caption={caption}
        onReveal={() => {
          const target = [
            ...(line.current?.querySelectorAll(`[${SUMMARY_READING}]`) ?? []),
          ]
            .find(
              reading =>
                reading.getAttribute(SUMMARY_READING) === hint.column.field,
            )
            ?.closest('td');
          if (!target) return;
          revealCell(target);
          target.focus({ preventScroll: true });
        }}
      />
    );
  };
  // Held for the footer alone where the table lets the hint's cell scroll.
  const heldHost = (at: string) => (host?.at === at ? host.pin : undefined);

  return (
    <TableRow
      ref={line}
      data-scope={row.over}
      // The muted layer is the row's own colour, and a pinned cell inherits
      // it: `bg-inherit` over a transparent row would let the columns it is
      // pinned over show through it.
      className={BAND_ROW.bottom}
    >
      {selectable && (
        <TableCell {...stickyCell(pins.select ?? heldHost(SELECT_HOST))}>
          {hintIn(SELECT_HOST, true)}
        </TableCell>
      )}
      {columns.map((column, index) => {
        const pin = pins.columns.get(column.field) ?? heldHost(column.field);
        const cells = byField.get(column.field) ?? [];
        return (
          <TableCell
            key={column.field}
            // A summarised cell is where the hint's button sends focus.
            {...(cells.length > 0 ? { tabIndex: -1 } : {})}
            // The footer is one of the rows a column's width has to hold
            // against: a summary wider than the width the user set would
            // push the column back out from underneath the rows.
            {...stickyCell(pin, {
              className: cn(column.width !== undefined && CLIPPED_CELL),
              style: columnWidth(column),
            })}
          >
            {hintIn(column.field, !selectable && index === 0)}
            {cells.map(cell => (
              <SummaryValue key={cell.function} cell={cell} reading />
            ))}
          </TableCell>
        );
      })}
      {/* Nothing to summarise about actions, but the row still has to be
          as wide as the ones above it. */}
      {actions && (
        <TableCell {...stickyCell(pins.actions, { className: ACTION_CELL })} />
      )}
      {/* And the same last cell every other row carries, so the muted
          footer band ends where the rows above it end. */}
      <FillerCell />
    </TableRow>
  );
}

/**
 * One number under its column: the function it came from, then the value,
 * both ending at the column's right edge where the digits line up with the
 * cells above. The function is named rather than coded — `SUM` is a token
 * from the config, and a reader is owed a word.
 */
export function SummaryValue({
  cell,
  reading = false,
}: {
  cell: SummaryCell;
  /**
   * Under a table column: marked for the watch on which columns are out of
   * view (`useOffscreenColumns`). The cards have no columns to scroll to.
   */
  reading?: boolean;
}) {
  const messages = useViewMessages();
  const display = useSurfaceDisplay();
  // In the words the column's own values take: the earliest of a date
  // column, the smallest of a number one.
  const fn = messages.label(summaryFunctionKey(cell.function, cell.cell));
  // Which field this number is of, and by which function — the heading says
  // the field, several rows above, and nothing on screen says the pair. A
  // `Tooltip` rather than the native `title` this used to be (D16): `title`
  // is the one affordance a touch user never has.
  const of = messages.label('label.summary.of', { fn, field: cell.label });
  return (
    <Tooltip>
      <TooltipTrigger
        render={
          <span
            className="fve:flex fve:items-baseline fve:justify-end fve:gap-1 fve:whitespace-nowrap"
            {...(reading ? { [SUMMARY_READING]: cell.field } : {})}
          />
        }
      >
        <span className={QUIET}>{fn}</span>
        <span data-slot="summary-value" className="fve:tabular-nums">
          {summaryText(cell, messages, display)}
        </span>
      </TooltipTrigger>
      <TooltipContent>{of}</TooltipContent>
    </Tooltip>
  );
}
