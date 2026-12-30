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

import type { KeyboardEvent, ReactNode } from 'react';
import { createContext, useContext, useEffect, useRef } from 'react';
import {
  ArrowLeftIcon,
  ChevronDownIcon,
  ChevronRightIcon,
  ChevronUpIcon,
  RotateCcwIcon,
} from 'lucide-react';
import { IconButton } from '../kit/IconButton.js';
import {
  NEXT_RECORD_KEYS,
  PREVIOUS_RECORD_KEYS,
  typing,
} from '../kit/surfaceKeys.js';
import { cn } from 'cn';
import type { RecordKey } from '../../model/index.js';
import type { DetailSection, RecordRow } from '../../record/index.js';
import { recordValue } from '../../record/index.js';
import type { RecordDetailSection } from '../../react/index.js';
import { LineAlert } from '../kit/alerts.js';
import { AlertAction, AlertTitle } from '../components/alert.js';
import { Button } from '../components/button.js';
import {
  Sheet,
  SheetClose,
  SheetDescription,
  SheetHeader,
  SheetTitle,
} from '../components/sheet.js';
import { Skeleton } from '../components/skeleton.js';
import { useSay, useViewMessages } from '../kit/MessagesProvider.js';
import { SheetContent } from '../kit/popups.js';
import {
  RenderBoundary,
  RenderSlot,
  type RenderFailureHandler,
} from '../kit/RenderBoundary.js';
import { MissingRecord } from './MissingRecord.js';
import { RowActions } from './RowActions.js';
import { FreshnessNote } from '../kit/FreshnessNote.js';
import { takeStop } from '../kit/roving.js';
import { useSurfaceDisplay } from '../kit/ViewSurface.js';
import { inRowCurrency } from '../kit/currency.js';
import { cellValue } from './cells.js';
import { blockOf } from './DetailStructure.js';
import { placeSections } from './detailPlacement.js';
import { useCharacterKeys } from '../kit/characterKeys.js';
import { keyboardFell } from '../kit/focus.js';
import type { RecordDetailController } from '../../react/useRecordDetail.js';

interface RecordDetailProps {
  detail: RecordDetailController;
  /** The row's own commands, as the list offers them, in the panel's header. */
  actions?(row: RecordRow): ReactNode;
  /**
   * The host's own sections for the record open (`RecordDetailSection`),
   * placed among the engine's field groups. Asked only while a record is in
   * hand, and each drawn inside a boundary of its own.
   */
  sections?(row: RecordRow): readonly RecordDetailSection[];
  /**
   * The record read the host's way, in place of the field groups and the
   * host's sections (`RecordDetailOptions.render`): drawn inside one
   * boundary, as a section is, while a record is in hand.
   */
  render?(row: RecordRow): ReactNode;
  /** The record's name in the header, in place of its key. */
  title?(row: RecordRow): string | undefined;
  /** Told of a host section that threw, as the workbench's other parts are. */
  onRenderFailure?: RenderFailureHandler;
  /**
   * The page the record was opened from, in its order (R2-97): with it the
   * header steps to the record before or after — buttons, and K／J — without
   * closing the panel. A record not on it (opened by a link) has no steps.
   */
  rows?: readonly RecordRow[];
  /**
   * The surface's command line (`BulkStatus`) for the record open, drawn in
   * the panel too: a command pressed in its header says how it went here,
   * where the reader is looking, rather than under rows the panel covers.
   * Asked anew for each record stepped to, so what it says is that
   * record's own (`ActionSurface.detailStatus`).
   */
  status?(key: RecordKey): ReactNode;
}

/**
 * The detail a host section is drawn inside: the record open there and the
 * section's title. A detail opened from something drawn in there (an
 * embed's row, G20) is a second layer: it reads this to say where it came
 * from and to offer the way back. The engine's own field groups hold
 * nothing that opens a detail, so only a host section provides it.
 */
interface DetailLayer {
  parent: RecordKey;
  section: string;
}

const DetailLayerContext = createContext<DetailLayer | null>(null);

/** Returns `true` when rendered inside an open record detail sheet layer. */
export function useIsInDetailLayer(): boolean {
  return useContext(DetailLayerContext) !== null;
}

/**
 * One record read whole, beside the list it was opened from.
 *
 * It opens at once with what the list had, and fills in as the whole record
 * comes; every field the definition declares is listed under its group, in
 * the reading a column would give it — and a long value (an error message, a
 * stack trace) whole, kept as written, scrollable and copyable. The row's
 * commands sit in the header, so acting on what was just read does not mean
 * closing it to find the row again; the panel follows the record after a
 * command, because the controller reads it again when the view's result
 * lands.
 *
 * Opened by its key alone (a link to a record the page does not hold, G2),
 * it says that it is reading, then shows the record — or says that the
 * record is not there, that the reader may not see it, or that it could not
 * be read, with a way to try again.
 */
export function RecordDetail({
  detail,
  actions,
  sections: hostSections,
  render,
  title: titleOf,
  onRenderFailure,
  rows,
  status,
}: RecordDetailProps) {
  const messages = useViewMessages();
  const characterKeys = useCharacterKeys();
  const { key, record } = detail;
  const row: RecordRow | null =
    key !== null && record ? { key, data: record } : null;
  // Opening on the record's key, the way the view manager opens on its
  // heading: it is where a reader starts, and the first focusable thing
  // is the row's command menu, whose tooltip would sit over the very key
  // it names. Tab from the key is the commands.
  const heading = useRef<HTMLHeadingElement>(null);
  // Where focus goes back to on close: the record's row, when the page has
  // it — the row a press opened it from, and the row a link's record stands
  // on — or wherever focus was before, which is Base UI's own answer. The
  // key is remembered past the close, which a controlling host may already
  // have turned to `null` by the time focus is handed back.
  const anchor = useRef<HTMLSpanElement>(null);
  const last = useRef<RecordKey | null>(null);
  useEffect(() => {
    if (key !== null) last.current = key;
  }, [key]);
  // A step takes away what was the record left's — its command line — and
  // the keyboard may have been on it (its Dismiss, its Stop): it lands on
  // the key of the record stepped to, where a reader starts, rather than
  // falling to the page, out of reach of the next J.
  useEffect(() => {
    if (key !== null && keyboardFell()) heading.current?.focus();
  }, [key]);
  const error = detail.error;
  // Opened from inside another detail: a sheet over a sheet. It stands in
  // from the one underneath, whose edge stays in sight (dimmed by the
  // stylesheet while this one is open), and trades the close button for a
  // way back named by the record underneath — the same close, said as
  // where it goes.
  const layer = useContext(DetailLayerContext);
  const nested = layer !== null;
  // A host's name for the record stands as the title, its key above it —
  // where the words 「记录详情」 stood, which the name makes redundant.
  const title = row ? titleOf?.(row) : undefined;
  return (
    <>
      <span ref={anchor} hidden data-slot="record-detail-anchor" />
      <Sheet
        open={key !== null}
        onOpenChange={open => {
          if (!open) detail.close();
        }}
      >
        <SheetContent
          data-slot="record-detail"
          data-layer={nested ? 'nested' : undefined}
          onKeyDown={event => {
            if (characterKeys) stepKey(event, detail, rows);
          }}
          aria-busy={detail.status === 'loading'}
          initialFocus={heading}
          finalFocus={() => rowOf(anchor.current, last.current) ?? true}
          showCloseButton={!nested}
          className={cn(nested ? 'fve:sm:max-w-[39rem]' : 'fve:sm:max-w-2xl')}
        >
          <SheetHeader className={cn('fve:gap-2', !nested && 'fve:pr-12')}>
            {layer ? (
              <div className="fve:-ml-2 fve:flex fve:min-w-0 fve:items-center fve:gap-1">
                <SheetClose
                  data-slot="record-detail-back"
                  render={<Button variant="ghost" size="sm" />}
                  aria-label={messages.label('label.record.detail.back', {
                    key: String(layer.parent),
                  })}
                  className="fve:min-w-0 fve:font-mono"
                >
                  <ArrowLeftIcon data-icon="inline-start" />
                  <span className="fve:truncate">{String(layer.parent)}</span>
                </SheetClose>
                <ChevronRightIcon
                  aria-hidden="true"
                  className="fve:size-3.5 fve:shrink-0 fve:text-muted-foreground"
                />
                <SheetDescription className="fve:truncate">
                  {messages.say(layer.section)}
                </SheetDescription>
              </div>
            ) : title !== undefined ? (
              <SheetDescription
                data-slot="record-detail-key"
                className="fve:font-mono fve:break-all"
              >
                {String(key)}
              </SheetDescription>
            ) : (
              <SheetDescription>
                {messages.label('label.record.detail')}
              </SheetDescription>
            )}
            <SheetTitle
              ref={heading}
              tabIndex={-1}
              className={cn(
                // No outline: where a reader lands, not a control (D94).
                'fve:break-all fve:outline-none',
                title === undefined && 'fve:font-mono',
                title !== undefined && 'fve:text-lg',
              )}
            >
              {title ?? (key === null ? '' : String(key))}
            </SheetTitle>
            {!layer && rows && <DetailStep detail={detail} rows={rows} />}
            {row && actions && (
              <div
                data-slot="record-detail-actions"
                className="fve:flex fve:gap-2"
              >
                <RowActions>{actions(row)}</RowActions>
              </div>
            )}
            {row && actions && status?.(row.key)}
          </SheetHeader>
          <div className="fve:relative fve:flex fve:min-h-0 fve:flex-1 fve:flex-col fve:gap-4 fve:overflow-y-auto fve:px-4 fve:pb-4">
            {error && (
              <LineAlert
                tone="error"
                data-slot="record-detail-error"
                data-code={error.code}
              >
                <AlertTitle>
                  {messages.issue(error)}
                  {record &&
                    ` ${messages.label('label.record.detail.partial')}`}
                </AlertTitle>
                {/* A refusal is the reader's standing, not a hiccup: trying
                    again would only be refused again. */}
                {error.code !== 'record.detail.forbidden' && (
                  <AlertAction>
                    <Button
                      variant="outline"
                      size="xs"
                      data-slot="record-detail-retry"
                      disabled={detail.status === 'loading'}
                      onClick={detail.reload}
                    >
                      <RotateCcwIcon data-icon="inline-start" />
                      {messages.label('label.record.detail.retry')}
                    </Button>
                  </AlertAction>
                )}
              </LineAlert>
            )}
            <FreshnessNote
              freshness={detail.freshness}
              slot="detail-freshness"
            />
            {detail.missing ? (
              <MissingRecord />
            ) : row && render ? (
              <DetailLayerContext.Provider
                value={{ parent: row.key, section: title ?? String(row.key) }}
              >
                {/* A failure is the record's it was drawn for: a step to
                    another record draws that one (#8002). By the key's
                    value, so the record read again is not drawn again. */}
                <RenderBoundary
                  name="detail"
                  resetKeys={[row.key]}
                  onFailure={onRenderFailure}
                >
                  <RenderSlot render={() => render(row)} />
                </RenderBoundary>
              </DetailLayerContext.Provider>
            ) : row ? (
              placeSections(detail.sections, hostSections?.(row) ?? []).map(
                placed =>
                  placed.host ? (
                    <HostSection
                      key={`host:${placed.section.id}`}
                      parent={row.key}
                      section={placed.section}
                      onRenderFailure={onRenderFailure}
                    />
                  ) : (
                    <FieldSection
                      key={`fields:${placed.section.id ?? '\u0000other'}`}
                      section={placed.section}
                      detail={detail}
                    />
                  ),
              )
            ) : (
              detail.status === 'loading' && <Reading />
            )}
            {detail.status === 'loading' && (
              <p className="fve:sr-only" role="status">
                {messages.label('label.record.detail.loading')}
              </p>
            )}
          </div>
        </SheetContent>
      </Sheet>
    </>
  );
}

/** One of the engine's sections: a field group of the definition. */
function FieldSection({
  section,
  detail,
}: {
  section: DetailSection;
  detail: RecordDetailController;
}) {
  const messages = useViewMessages();
  const display = useSurfaceDisplay();
  const record = detail.record;
  const heading = `record-detail-${section.id ?? 'other'}`;
  return (
    <section
      aria-labelledby={heading}
      data-slot="record-detail-section"
      className="fve:flex fve:flex-col fve:gap-2"
    >
      <h3 id={heading} className="fve:text-sm fve:font-semibold">
        {section.label === null
          ? messages.label('label.record.detail.other')
          : messages.say(section.label)}
      </h3>
      <dl className="fve:grid fve:grid-cols-[minmax(6rem,max-content)_minmax(0,1fr)] fve:gap-x-4 fve:gap-y-2">
        {section.fields.map(field => {
          const value = record ? recordValue(record, field.field) : undefined;
          const shown =
            value === undefined && detail.status === 'loading' ? (
              <Skeleton className="fve:h-4 fve:w-24" />
            ) : (
              (cellValue(
                value,
                inRowCurrency(field, record ?? undefined),
                messages,
                display,
                'detail',
              ) ?? '—')
            );
          // A structure or a paragraph takes the whole width, under its
          // label (`blockOf`).
          const block = blockOf(value);
          return (
            <div key={field.field} className="fve:contents">
              <dt
                className={cn(
                  'fve:text-muted-foreground',
                  block && 'fve:col-span-2',
                )}
              >
                {messages.say(field.label)}
              </dt>
              <dd
                data-block={block ? '' : undefined}
                className={cn(
                  'fve:min-w-0 fve:[overflow-wrap:anywhere]',
                  block,
                )}
              >
                {shown}
              </dd>
            </div>
          );
        })}
      </dl>
    </section>
  );
}

/**
 * One of the host's sections, headed and labelled the way the engine's are
 * — a reader moving by headings meets them in the same outline — and drawn
 * inside a boundary of its own, so a section that throws says so in its
 * place and leaves the record and the other sections standing.
 */
function HostSection({
  parent,
  section,
  onRenderFailure,
}: {
  parent: RecordKey;
  section: RecordDetailSection;
  onRenderFailure?: RenderFailureHandler;
}) {
  const heading = `record-detail-host-${section.id}`;
  const say = useSay();
  return (
    <section
      aria-labelledby={heading}
      data-slot="record-detail-section"
      data-host=""
      data-section={section.id}
      className="fve:flex fve:flex-col fve:gap-2"
    >
      <h3 id={heading} className="fve:text-sm fve:font-semibold">
        {say(section.title)}
      </h3>
      <DetailLayerContext.Provider value={{ parent, section: section.title }}>
        {/* The section is the same across a step (keyed by its id), and
            what it caught is the record's it was drawn for (#8002). */}
        <RenderBoundary
          name="detail"
          resetKeys={[parent]}
          onFailure={onRenderFailure}
        >
          <RenderSlot render={section.render} />
        </RenderBoundary>
      </DetailLayerContext.Provider>
    </section>
  );
}

/**
 * What stands in the detail while a record opened by its key alone is read:
 * the shape of a section, never a blank panel. What it is doing is said to a
 * screen reader by the detail's status line.
 */
function Reading() {
  return (
    <div
      data-slot="record-detail-reading"
      aria-hidden="true"
      className="fve:flex fve:flex-col fve:gap-2"
    >
      <Skeleton className="fve:h-4 fve:w-32" />
      <Skeleton className="fve:h-4 fve:w-full" />
      <Skeleton className="fve:h-4 fve:w-3/4" />
      <Skeleton className="fve:h-4 fve:w-2/3" />
    </div>
  );
}

/**
 * The row of `key` among the rows the detail was drawn beside — the result
 * the anchor sits in — made the rows' one Tab stop, so focus lands on the
 * row itself rather than on the first control inside it; `null` when that
 * page does not hold it.
 */
function rowOf(
  anchor: HTMLElement | null,
  key: RecordKey | null,
): HTMLElement | null {
  const scope = anchor?.parentElement;
  if (!scope || key === null) return null;
  const text = String(key);
  const rows = [...scope.querySelectorAll<HTMLElement>('[data-row-key]')];
  const row = rows.find(one => one.dataset.rowKey === text) ?? null;
  takeStop(row, rows);
  return row;
}

/** Where the open record stands on the page, and its neighbours. */
function neighbours(
  key: RecordKey | null,
  rows: readonly RecordRow[] | undefined,
): { at: number; previous?: RecordRow; next?: RecordRow } | null {
  if (key === null || !rows) return null;
  const at = rows.findIndex(row => row.key === key);
  if (at < 0) return null;
  return { at, previous: rows[at - 1], next: rows[at + 1] };
}

/**
 * K and J step to the record before and after, wherever the keyboard is in
 * the panel but a field (R2-97) — not ↑ and ↓, which scroll a long record.
 * A step opens the neighbour in this panel, as a press on its row would, so
 * the address follows (`?id=`).
 */
function stepKey(
  event: KeyboardEvent,
  detail: RecordDetailController,
  rows: readonly RecordRow[] | undefined,
) {
  if (event.metaKey || event.ctrlKey || event.altKey) return;
  const key = event.key.toLowerCase();
  if (key !== 'j' && key !== 'k') return;
  if (typing(event.target)) return;
  // A key pressed in a detail opened over this one (a second layer, drawn
  // in a portal of its own) reaches here through React's tree: it is that
  // layer's, and stepping this one would put B under a layer opened from
  // A's section (#8002).
  if (!event.currentTarget.contains(event.target as Node)) return;
  const place = neighbours(detail.key, rows);
  const to = key === 'j' ? place?.next : place?.previous;
  if (!to) return;
  event.preventDefault();
  detail.open(to);
}

/**
 * 「上一条／下一条」 in the header, with where the record stands. At the
 * page's end the button stays where the keyboard is, says why it goes
 * nowhere, and takes no press (`aria-disabled`, as a held action does).
 */
function DetailStep({
  detail,
  rows,
}: {
  detail: RecordDetailController;
  rows: readonly RecordRow[];
}) {
  const messages = useViewMessages();
  const characterKeys = useCharacterKeys();
  const place = neighbours(detail.key, rows);
  if (!place || rows.length < 2) return null;
  const step = (
    to: RecordRow | undefined,
    name: 'label.record.detail.previous' | 'label.record.detail.next',
    end: 'label.record.detail.first' | 'label.record.detail.last',
    keys: string,
    icon: ReactNode,
  ) => (
    <IconButton
      variant="ghost"
      size="icon-sm"
      label={messages.label(to ? name : end)}
      aria-keyshortcuts={characterKeys ? keys : undefined}
      focusableWhenDisabled
      aria-disabled={to ? undefined : true}
      className="fve:aria-disabled:opacity-50"
      onClick={() => {
        if (to) detail.open(to);
      }}
    >
      {icon}
    </IconButton>
  );
  return (
    <div
      data-slot="record-detail-step"
      className="fve:-ml-2 fve:flex fve:items-center fve:gap-1"
    >
      {step(
        place.previous,
        'label.record.detail.previous',
        'label.record.detail.first',
        PREVIOUS_RECORD_KEYS,
        <ChevronUpIcon />,
      )}
      {step(
        place.next,
        'label.record.detail.next',
        'label.record.detail.last',
        NEXT_RECORD_KEYS,
        <ChevronDownIcon />,
      )}
      <span className="fve:text-sm fve:text-muted-foreground fve:tabular-nums">
        {messages.label('label.record.detail.position', {
          index: place.at + 1,
          total: rows.length,
        })}
      </span>
    </div>
  );
}
