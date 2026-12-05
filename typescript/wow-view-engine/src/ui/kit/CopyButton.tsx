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

import { useEffect, useRef, useState } from 'react';
import { CheckIcon, CopyIcon } from 'lucide-react';
import { cn } from 'cn';
import { copyText } from './copyText.js';
import { IconButton } from './IconButton.js';
import { useViewMessages } from './MessagesProvider.js';

/**
 * How long a settled copy stands before the button offers again.
 *
 * Long enough to be read, short enough that the row does not keep a stale
 * "Copied" on it: the tick is an answer to a press, not a state of the
 * record.
 */
const SETTLE_MS = 1500;

/**
 * How the button comes and goes.
 *
 * Revealed on hover and on its own focus, because one of these per row would
 * otherwise put a column of grey icons down every table — the value is what
 * the column is for, and the means to take it away is not. Two rules keep
 * that from becoming a control nobody can reach:
 *
 * - **opacity, never `display: none`** — a hidden button is out of the tab
 *   order, and the keyboard is the one way in that has no hover at all. It
 *   is always focusable, and focusing it shows it (`focus-visible`, which the
 *   pointer does not trigger);
 * - **`(hover: hover)` guards the hiding rather than the showing** — on a
 *   touch screen there is no hover to reveal anything with, so the button is
 *   simply always there. Tailwind wraps `group-hover` in that same query, so
 *   hiding unconditionally and revealing under it would hide the button on a
 *   phone for good.
 *
 * Either group answers: the row (`group/row`, what the table and a card's
 * field row carry) and the cell itself (`group/copyable`, which `cellValue`
 * always draws — the readings are exported, and a host drawing one in its
 * own markup has no row of ours to hover).
 */
const REVEAL = [
  'fve:transition-opacity',
  'fve:[@media(hover:hover)]:opacity-0',
  'fve:group-hover/row:opacity-100',
  'fve:group-hover/copyable:opacity-100',
  'fve:focus-visible:opacity-100',
];

/** What the last press settled as; `null` while the button is just offering. */
type Outcome = 'copied' | 'failed' | null;

interface CopyButtonProps {
  /**
   * The text the clipboard is given — and the text the button is named
   * after, so a reader hears which of a page full of these it has landed on.
   * It is what the cell shows, not what the record holds: a copy that came
   * back as thirteen digits where the screen said a date would be a second,
   * quieter reading of the value.
   */
  value: string;
  /** Layout only; the button's own look is `ghost` / `icon-xs`. */
  className?: string;
}

/**
 * A value's own copy button.
 *
 * There is no `Copy` in the registry, so this is the one wrapper over
 * `IconButton` that pairs the clipboard with the two words it can come back
 * with. Everything else about it is already decided elsewhere: `IconButton`
 * gives it a name in one string said twice (tooltip and `aria-label`), and
 * the catalogue gives the wording.
 *
 * **The outcome is said, not only shown.** The word appears on the control
 * the user just pressed, and a screen reader does not re-read a button it is
 * already sitting on; a live region mounted with the settled sentence is how
 * `SaveActions` says the same kind of thing. It is mounted per outcome rather
 * than kept empty on every row — `DashboardGrid` gives the reason: a dozen
 * empty regions is a dozen things for a reader to walk past, and only the
 * button that was pressed ever has anything to say.
 */
export function CopyButton({ value, className }: CopyButtonProps) {
  const messages = useViewMessages();
  // The answer is the value's it copied: a button handed another value —
  // the record's detail stepped to the next record, its field the same
  // button (#8002) — offers again rather than saying that value was copied.
  const [settled, setSettled] = useState<{
    value: string;
    outcome: Exclude<Outcome, null>;
  } | null>(null);
  const outcome: Outcome =
    settled && settled.value === value ? settled.outcome : null;
  // One timer, and it is cleared when the row unmounts under it — a page
  // turn while the tick is up would otherwise set state on a gone button.
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);
  useEffect(
    () => () => {
      if (timer.current !== null) clearTimeout(timer.current);
    },
    [],
  );

  const settle = (copied: string, next: Exclude<Outcome, null>) => {
    setSettled({ value: copied, outcome: next });
    if (timer.current !== null) clearTimeout(timer.current);
    timer.current = setTimeout(() => setSettled(null), SETTLE_MS);
  };

  // The Clipboard API, or the `copy` command where there is none (plain
  // HTTP) or it was refused; failed only when both are.
  const copy = async () => {
    const copied = value;
    settle(copied, (await copyText(copied)) ? 'copied' : 'failed');
  };

  const label =
    outcome === 'copied'
      ? messages.label('label.copied')
      : outcome === 'failed'
        ? messages.label('label.copy-failed')
        : messages.label('label.copy-of', { value });

  return (
    <>
      <IconButton
        label={label}
        variant="ghost"
        size="icon-xs"
        data-slot="cell-copy"
        data-outcome={outcome ?? undefined}
        className={cn(REVEAL, className)}
        onClick={() => void copy()}
      >
        {outcome === 'copied' ? <CheckIcon /> : <CopyIcon />}
      </IconButton>
      {outcome !== null && (
        <span
          data-slot="cell-copy-announcement"
          role="status"
          className="fve:sr-only"
        >
          {label}
        </span>
      )}
    </>
  );
}
