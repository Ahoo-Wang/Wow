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

import { useId } from 'react';
import { ChevronDownIcon, RefreshCwIcon } from 'lucide-react';
import type { RefreshController } from '../../react/index.js';
import { Button } from '../components/button.js';
import { ButtonGroup } from '../components/button-group.js';
import {
  DropdownMenu,
  DropdownMenuLabel,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuTrigger,
} from '../components/dropdown-menu.js';
import { Spinner } from '../components/spinner.js';
import { IconButton, IconTooltip } from '../kit/IconButton.js';
import {
  useViewMessages,
  type MessageFormatters,
} from '../kit/MessagesProvider.js';
import { DropdownMenuContent } from '../kit/popups.js';
import { TEXT_UI } from '../kit/layout.js';
import { cn } from 'cn';
import { useKindWord } from '../kit/kinds.js';
import { useRefreshCountdown } from '../../react/useAutoRefresh.js';

/** The value the radio group carries for "no automatic refresh". */
const OFF = 'off';

export interface RefreshControlProps {
  refresh: RefreshController;
  /**
   * `ghost` above a result, where a toolbar must not compete with the rows
   * under it; `outline` in a title bar, among controls that all wear one.
   */
  variant?: 'ghost' | 'outline';
  /**
   * Whether something other than this view's own query makes a refresh
   * pointless right now — a dashboard still resolving its references. The
   * controller's own `loading` is added to it.
   */
  busy?: boolean;
  /**
   * One line at the top of the menu, for a surface whose timer is not the
   * open view's alone: a dashboard holds one timer for every panel, and the
   * interval saved in a referenced view is ignored inside it.
   */
  note?: string;
  /**
   * Whether the `▾` offers the intervals (on by default). An embed turns it
   * off: how often a board renews itself is its author's, and the host's
   * `autoRefresh` — a reader of someone else's page gets the one press.
   */
  choose?: boolean;
  /** True while the workbench is switching views: keeps both halves inert. */
  disabled?: boolean;
}

/**
 * Refreshing the view: one press for now, the `▾` for how often by itself.
 *
 * The two halves are one control because they answer one question — how the
 * numbers on screen get renewed — and two separate buttons would give the
 * rare choice the weight of the daily one. The primary half is exactly
 * the one-shot refresh it has always been.
 *
 * What the menu offers is cut to what the limits admit: an interval the
 * kernel would refuse is **absent** rather than disabled (D4), and a view
 * with no interval to choose gets no `▾` at all rather than a chevron that
 * opens on the state it is already in.
 *
 * Choosing writes `refresh.interval` into the draft and applies it, which is
 * the edit-then-apply path sorting and column changes take (D3's exception):
 * the runtime's timer reads `applied`, so an edit that stopped short of
 * applying would change the config and nothing else. While an interval is in
 * force the button wears the cadence — it says *this view refreshes itself
 * every 30s*, a fact about the view rather than a fourth credential
 * competing with the three of D2, which say whether what is on screen has
 * been applied, run, or saved.
 *
 * The two halves therefore answer to two different ages of the same member,
 * and deliberately: the menu marks the **picked** interval, because that is
 * the editor's value and what a save would write, while the cadence says the
 * one **in force**, because it is a claim about what is happening. They
 * differ only while a draft the kernel refuses holds `apply` back — the
 * state the strip above the result is already explaining — and in it the
 * older number is the true one. Reading the draft in both places would put a
 * cadence on the button that nothing is running to.
 *
 * The UI invents no reason of its own for the timer to stop: the four the
 * runtime holds it for (`docs/design/runtime.md`) are the whole list.
 *
 * What the cadence says while the timer runs is the time **left** of it, and
 * it ticks: the runtime publishes when the next refresh is due, and the
 * control counts to that one number rather than keeping a clock of its own.
 * A cadence that only ever said "30s" answered a question nobody had — how
 * often, which the menu already says — while the question a person actually
 * asks of a screen that moves by itself is *when*.
 */
export function RefreshControl({
  refresh,
  variant = 'ghost',
  busy = false,
  note,
  choose = true,
  disabled = false,
}: RefreshControlProps) {
  const messages = useViewMessages();
  const word = useKindWord();
  const { interval, chosen, intervals, unsound } = refresh;
  // Ticks only while the runtime has a timer armed, and only for as long as
  // this control is mounted.
  const countdown = useRefreshCountdown(refresh);
  // The credential answers to the interval in force, never to the picked
  // one: while a refused draft holds `apply` back the two differ, and what
  // the button claims is happening had better be what is happening.
  const cadence =
    interval === null ? null : refreshIntervalLabel(interval, messages);
  // Nothing on offer, nothing running and nothing to mend: a chevron here
  // would open a menu whose only item is the state the view is already in.
  // The last two matter when the limits leave no rung at all — one keeps the
  // way out of an interval that is running, the other the way out of a
  // `refresh` member admission refuses, which `Off` is what repairs.
  const choosable =
    choose && (intervals.length > 0 || interval !== null || unsound);
  // The count while a timer is armed; zero while the refresh it counted down
  // to is the request in flight — the spinner beside it says which zero this
  // is, and blanking the text instead would move the buttons next to it at
  // the one moment the user is watching this spot. When the runtime is
  // holding the timer for one of its other three reasons — an editor with
  // focus, a hidden page, a refused draft — there is no due time to count to
  // and no refresh under way, so it falls back to the cadence itself: the
  // view still refreshes every 30s, the clock on it is merely paused, and a
  // frozen "7s" would be a countdown that stopped counting.
  const reading = countdown ?? (refresh.status === 'loading' ? 0 : null);
  const cadenceId = useId();

  return (
    <ButtonGroup
      data-slot="refresh-control"
      aria-label={messages.label('label.toolbar.freshness')}
    >
      {/* The tooltip stays on while the cadence is showing. The text beside
          the icon is the state the button reports, not what pressing it
          does — "30s" never says "Refresh" — so the name is still the only
          place the action is written. */}
      <IconButton
        label={messages.label('label.toolbar.refresh')}
        variant={variant}
        size="sm"
        data-slot="refresh-now"
        onClick={refresh.refreshNow}
        disabled={busy || disabled || refresh.status === 'loading'}
        // Said as well as drawn: the cadence beside the word is a fragment,
        // and a screen reader reaching the button gets the sentence it
        // stands for rather than two words in a row — through
        // `aria-describedby`, which every reader has, rather than the draft
        // `aria-description` only Chromium implements.
        aria-describedby={cadence === null ? undefined : cadenceId}
      >
        {/* The vendored spinner announces itself as `status "Loading"` in
            English whatever the host's catalogue says, so the name is handed
            to it here, where the component is used. */}
        {refresh.status === 'loading' ? (
          <Spinner aria-label={messages.label('label.status.loading')} />
        ) : (
          <RefreshCwIcon />
        )}
        {/* No word on the button (D12): a function is its icon, and the
            only text a control here carries is the state it reports — the
            cadence, when an interval is running. */}
        {interval !== null && (
          <span
            data-slot="refresh-countdown"
            // One grid cell holding the reading and, invisibly, the widest
            // reading this interval can produce. `tabular-nums` keeps two
            // digits the same width as two other digits; nothing but a
            // reserved box keeps "10s" the same width as "9s", or "1 min"
            // the same width as "59s" — and a button that changes width
            // once a second walks the controls beside it across the bar.
            className={cn(
              'fve:text-muted-foreground fve:grid fve:tabular-nums',
              TEXT_UI,
            )}
            // A screen reader is told the cadence once, as a sentence, by
            // the button's description. A number that changes every
            // second would be read out every second, which is the opposite
            // of being told what this button does.
            aria-hidden
          >
            {widestReadings(interval, messages).map(text => (
              <span
                key={text}
                className="fve:invisible fve:col-start-1 fve:row-start-1"
              >
                {text}
              </span>
            ))}
            {/* Not a dot: the dot is "edited, not applied", and this is not
                that. A number says which cadence as well as that there is
                one, which a mark alone never could. Right-aligned, so the
                unit word stays put while the digits in front of it shrink.
                Drawn from the attribute rather than written as text: text
                inside the button is its visible label, which its name must
                hold (WCAG 2.5.3), and a name that changed every second
                would be the countdown read out again. The description
                says the cadence once, in words. */}
            <span
              data-slot="refresh-cadence"
              data-reading={
                reading === null ? cadence : remainingLabel(reading, messages)
              }
              className="fve:col-start-1 fve:row-start-1 fve:justify-self-end fve:after:content-[attr(data-reading)]"
            />
          </span>
        )}
      </IconButton>
      {/* The sentence the button points at, drawn nowhere and written only
          while an interval runs — the one time the button addresses it.
          No `data-slot`, so the group's joined-edge rules, which pick their
          members by that attribute, pass over it. */}
      {cadence !== null && (
        <span id={cadenceId} className="fve:sr-only">
          {messages.label(word('label.refresh.on'), { interval: cadence })}
        </span>
      )}

      {choosable && (
        <DropdownMenu>
          <IconTooltip
            label={messages.label('label.refresh.auto')}
            render={
              <DropdownMenuTrigger
                render={
                  <Button
                    variant={variant}
                    size="icon-sm"
                    data-slot="refresh-interval"
                    disabled={disabled}
                    // Not disabled while a query runs: an interval is a
                    // decision about the next hour, and the runtime already
                    // replaces an in-flight request when the applied config
                    // moves under it.
                  />
                }
              />
            }
          >
            <ChevronDownIcon />
          </IconTooltip>
          <DropdownMenuContent align="end">
            <DropdownMenuRadioGroup
              // The picked one, which is the editor's value — like the
              // layout switch or the page size, both of which read the
              // draft. What is marked is what a save would write.
              value={chosen === null ? OFF : String(chosen)}
              // Base UI types a radio group's value as `any`; naming the
              // parameter's type keeps that `any` out of this file, and
              // every value in the group is written by the two lines below.
              onValueChange={(next: string) =>
                refresh.setInterval(next === OFF ? null : Number(next))
              }
            >
              <DropdownMenuLabel>
                {messages.label('label.refresh.auto')}
              </DropdownMenuLabel>
              {note !== undefined && (
                <DropdownMenuLabel
                  data-slot="refresh-note"
                  className="fve:text-muted-foreground fve:max-w-56 fve:font-normal fve:whitespace-normal"
                >
                  {note}
                </DropdownMenuLabel>
              )}
              <DropdownMenuRadioItem value={OFF} closeOnClick>
                {messages.label('label.refresh.off')}
              </DropdownMenuRadioItem>
              {intervals.map(seconds => (
                <DropdownMenuRadioItem
                  key={seconds}
                  value={String(seconds)}
                  closeOnClick
                >
                  {refreshIntervalLabel(seconds, messages)}
                </DropdownMenuRadioItem>
              ))}
            </DropdownMenuRadioGroup>
          </DropdownMenuContent>
        </DropdownMenu>
      )}
    </ButtonGroup>
  );
}

/**
 * An interval as a person says it: whole hours as hours, whole minutes as
 * minutes, anything else in seconds.
 *
 * The units are three keys rather than one sentence with a unit word in it,
 * because a language that writes "1 分钟" where English writes "1 min" is
 * not translating a word but the whole phrase.
 */
function refreshIntervalLabel(
  seconds: number,
  messages: MessageFormatters,
): string {
  if (seconds >= 3600 && seconds % 3600 === 0)
    return messages.label('label.refresh.hours', { count: seconds / 3600 });
  if (seconds >= 60 && seconds % 60 === 0)
    return messages.label('label.refresh.minutes', { count: seconds / 60 });
  return messages.label('label.refresh.seconds', { count: seconds });
}

/**
 * What is left of the interval, as a person says it: under a minute in
 * seconds, under an hour in whole minutes, otherwise in whole hours.
 *
 * Rounded **down** at every band, so "4 min" is the truth for the whole of
 * the fifth minute rather than "5 min" being a promise the timer keeps
 * breaking; the last band counts the seconds out to one, and zero is the
 * refresh itself. `mm:ss` was the other candidate and is rejected: a stopwatch
 * face asks to be read precisely, and nobody is timing anything here — the
 * reason this number is on screen is to say roughly how long until the
 * numbers under it move.
 */
function remainingLabel(seconds: number, messages: MessageFormatters): string {
  if (seconds >= 3600)
    return messages.label('label.refresh.hours', {
      count: Math.floor(seconds / 3600),
    });
  if (seconds >= 60)
    return messages.label('label.refresh.minutes', {
      count: Math.floor(seconds / 60),
    });
  return messages.label('label.refresh.seconds', { count: seconds });
}

/**
 * The widest reading a countdown from this interval can show, one per unit
 * band it passes through — at most three strings, whatever the interval.
 *
 * They are rendered invisibly under the live one rather than turned into a
 * `ch` width, because the unit words are the catalogue's: "min" and "秒" are
 * not the same width, and neither is a width a digit count can predict.
 */
function widestReadings(
  interval: number,
  messages: MessageFormatters,
): string[] {
  const bands = [Math.min(interval, 59)];
  if (interval >= 60) bands.push(Math.min(interval, 3599));
  if (interval >= 3600) bands.push(interval);
  return [...new Set(bands.map(seconds => remainingLabel(seconds, messages)))];
}
