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

import { useCallback, useEffect, useState } from 'react';
import type { Issue, RecordData, RecordKey } from '../model/index.js';
import {
  detailSections,
  type DetailSection,
  type RecordRow,
} from '../record/index.js';
import type { QueryStatus, RecordViewRuntime } from '../runtime/index.js';
import { recordReadIssue } from '../runtime/failure/issues.js';
import type { ReadFreshness } from '../runtime/source.js';
import { rowsOnScreen } from './recordSelection.js';
import { useViewRuntime } from './useViewRuntime.js';

/**
 * Who says which record the detail has open, as `value` and `onChange` say
 * it on an input.
 *
 * Leaving `open` out lets the detail own it: a press on a row opens that
 * row, the close button closes it. Passing it — a key, or `null` for none —
 * puts the host in charge: every later value opens what it names, whether or
 * not that record is on the page, and a press or a close only asks
 * (`onOpenChange`), so a host that keeps the key in its address (`?id=`)
 * opens the same record from the link.
 */
export interface RecordDetailControl {
  /**
   * The record open in the detail, by its row key, or `null` for none. A key
   * is matched against the page's rows as it is (`===`): hand it over in the
   * type the rows carry it in.
   */
  open?: RecordKey | null;
  /**
   * Told whenever the reader opens a record (its key) or closes the detail
   * (`null`) — in either mode, so a host can follow the detail without owning
   * it. Not told when `open` itself changes: that is the host's own doing.
   */
  onOpenChange?(key: RecordKey | null): void;
}

export interface RecordDetailController {
  /** The record open in the detail, or `null` while none is. */
  key: RecordKey | null;
  /**
   * What the detail shows: the whole record once it has come, and the row
   * the page already had until then — so the detail opens at once, with what
   * was on screen, and fills in rather than blinking empty first. `null`
   * while a record opened by its key alone (a link to one not on the page)
   * has not been read yet, and after it could not be.
   */
  record: RecordData | null;
  /** Whether `record` is the whole record rather than the page's row. */
  complete: boolean;
  /**
   * Reading the whole record: `idle` while none is open, `loading` until
   * this open — or the view's latest result — is answered, then how it was.
   */
  status: QueryStatus;
  /**
   * Why the whole record could not be read, in the source's words:
   * `record.detail.forbidden` when the source refused the reader
   * (HTTP 401 or 403), `record.detail.failed` otherwise.
   */
  error: Issue | null;
  /** The record is no longer there: deleted, or out of the injected scope. */
  missing: boolean;
  /**
   * How fresh the source said the record read whole is, or that there is none
   * (`missing`): an index that is behind may not know yet what changed. Left
   * out until a read has answered.
   */
  freshness?: ReadFreshness;
  /** How the detail is laid out: the definition's groups (`detailSections`). */
  sections: readonly DetailSection[];
  open(row: RecordRow): void;
  close(): void;
  /** Reads the whole record again — the way out of a failed read. */
  reload(): void;
}

/**
 * A record is a key in one view: the same key in another view — another
 * dataset kept under the same detail control — is another record, so what
 * was read or seeded holds the runtime it came from too (#5513).
 */
interface Read {
  runtime: RecordViewRuntime;
  key: RecordKey;
  whole: RecordData | null;
  error: Issue | null;
  missing: boolean;
  freshness: ReadFreshness | undefined;
  /**
   * Which of the view's results the read answered, boxed so that "no result
   * yet" is an answer too. The detail is loading while it answers an older
   * one than the latest, or another attempt than the latest.
   */
  answered: { landed: number | undefined; attempt: number };
}

/** The page's row a record opened with, kept while that record stays open. */
interface Seed {
  runtime: RecordViewRuntime | null;
  key: RecordKey;
  row: RecordData;
}

/**
 * One record's detail: what an operator opens to
 * read a failure whole — the message a column clipped, the stack trace no
 * column holds.
 *
 * The record is read on its own (`runtime.fetchRecord`), and read again each
 * time the view's result lands: a command run from the list or from the
 * detail refreshes the view, and the detail then says what the record is
 * now, not what it was when it was opened. A read that a newer one or a
 * close overtakes is dropped.
 *
 * A record may be opened by its key alone (`control.open`, G2): a link to
 * one the page does not hold. It then starts from the page's row when the
 * page has it, and from nothing — `loading`, then the record, `missing`
 * or `error` — when it does not.
 */
export function useRecordDetail(
  runtime: RecordViewRuntime | null,
  control: RecordDetailControl = {},
): RecordDetailController {
  const state = useViewRuntime(runtime);
  const { open: held, onOpenChange } = control;
  const controlled = held !== undefined;
  const [own, setOwn] = useState<RecordKey | null>(null);
  const key = controlled ? held : own;
  const [seed, setSeed] = useState<Seed | null>(null);
  const [read, setRead] = useState<Read | null>(null);
  const [attempt, setAttempt] = useState(0);
  const landed = state?.result?.receivedAt;
  // A closed detail forgets what it read, so opening the same record again
  // starts from the page's row rather than from an old answer — a failure
  // or a "no longer there" that may no longer be true.
  if (key === null && read !== null) setRead(null);

  useEffect(() => {
    if (!runtime || key === null) return;
    const controller = new AbortController();
    const answered = { landed, attempt };
    // Told before the record is handed over (`RecordViewRuntime.fetchRecord`).
    let freshness: ReadFreshness | undefined;
    const reading = runtime.fetchRecord(key, {
      signal: controller.signal,
      onFreshness: reported => {
        freshness = reported;
      },
    });
    reading.then(
      whole => {
        if (controller.signal.aborted) return;
        setRead({
          runtime,
          key,
          whole,
          error: null,
          missing: whole === null,
          freshness,
          answered,
        });
      },
      async (failure: unknown) => {
        if (controller.signal.aborted) return;
        const error = await recordReadIssue(failure);
        if (controller.signal.aborted) return;
        // A failed read keeps what an earlier one of the same record had,
        // and how fresh that was.
        setRead(was => {
          const kept = was && sameRecord(was, runtime, key) ? was : null;
          return {
            runtime,
            key,
            whole: kept?.whole ?? null,
            error,
            missing: false,
            freshness: kept?.whole ? kept.freshness : undefined,
            answered,
          };
        });
      },
    );
    return () => controller.abort();
  }, [runtime, key, landed, attempt]);

  const open = useCallback(
    (row: RecordRow) => {
      setSeed({ runtime, key: row.key, row: row.data });
      if (!controlled) setOwn(row.key);
      onOpenChange?.(row.key);
    },
    [controlled, onOpenChange, runtime],
  );
  const close = useCallback(() => {
    if (!controlled) setOwn(null);
    onOpenChange?.(null);
  }, [controlled, onOpenChange]);
  const reload = useCallback(() => setAttempt(n => n + 1), []);

  const current =
    key !== null && read && sameRecord(read, runtime, key) ? read : null;
  const onPage =
    key === null
      ? undefined
      : state && rowsOnScreen(state)?.rows.find(row => row.key === key)?.data;
  const shown =
    key === null
      ? null
      : (current?.whole ??
        onPage ??
        (seed && sameRecord(seed, runtime, key) && holdsFields(seed.row)
          ? seed.row
          : null) ??
        null);
  const reading =
    current === null ||
    current.answered.landed !== landed ||
    current.answered.attempt !== attempt;
  return {
    key,
    record: shown,
    complete: current?.whole != null,
    status:
      key === null
        ? 'idle'
        : reading
          ? 'loading'
          : current.error
            ? 'error'
            : 'success',
    error: current?.error ?? null,
    missing: current?.missing ?? false,
    ...(current?.freshness ? { freshness: current.freshness } : {}),
    sections: runtime ? detailSections(runtime.definition) : [],
    open,
    close,
    reload,
  };
}

/**
 * Whether a row opened with holds anything: one opened by its key with no
 * row is nothing to draw, nor to act on, before it is read.
 */
function holdsFields(row: RecordData): boolean {
  return Object.keys(row).length > 0;
}

/** Whether what was read or seeded is this view's record of this key. */
function sameRecord(
  held: { runtime: RecordViewRuntime | null; key: RecordKey },
  runtime: RecordViewRuntime | null,
  key: RecordKey,
): boolean {
  return held.runtime === runtime && sameRecordKey(held.key, key);
}

/**
 * Whether two keys name the same record, as the detail judges it: the
 * same value of the same type, so `1` and `"1"` are two records. Asked
 * too of which records a command is for (`KeyedActionRunner.isFor`); the
 * detail's boundaries compare their key by the same `===`, as
 * react-error-boundary's `Object.is`.
 */
export function sameRecordKey(a: RecordKey, b: RecordKey): boolean {
  return a === b;
}
