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

import { formatNumber } from '../../runtime/reading/numbers.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { useSurfaceDisplay } from '../kit/ViewSurface.js';

/** The smallest time the footer says; anything under it is 「<0.01 秒」. */
const MIN_SHOWN_SECONDS = 0.01;

/**
 * The analysis result's footer: 「正在显示 12 组，耗时 0.38 秒」 — or, with no
 * dimension, only 「耗时 0.38 秒」. An ungrouped answer is one row that is
 * every record in the range; 「1 组」 counted a grouping nobody asked for,
 * and 「1 行」 would count what the reader can see at a glance. What is left
 * worth saying is how long it took.
 *
 * The time reads as a person reads a stopwatch: two decimals under a
 * second, where the difference between 0.04 and 0.38 is the difference a
 * reader notices, and one above it.
 */
export function AnalysisCaption({
  rows,
  elapsedMs,
}: {
  /** The groups on screen; `null` when nothing was grouped. */
  rows: number | null;
  elapsedMs: number | null;
}) {
  const messages = useViewMessages();
  const { locale } = useSurfaceDisplay();
  const seconds = (elapsedMs ?? 0) / 1000;
  // Under a hundredth it rounds to 「0 秒」, which reads as nothing having
  // been asked (the 2026-09-23 audit, P2-9): it is said as below the
  // smallest step the footer shows.
  const time =
    seconds < MIN_SHOWN_SECONDS
      ? `<${formatNumber(MIN_SHOWN_SECONDS, undefined, locale)}`
      : formatNumber(
          seconds,
          { maximumFractionDigits: seconds < 1 ? 2 : 1 },
          locale,
        );
  return (
    <div
      data-slot="analysis-caption"
      // On the right, where the record view's pager is: the left of the
      // row is where a reader starts the report, and this is its footnote
      // (the user's 2026-09-23 review).
      className="fve:text-muted-foreground fve:text-right fve:text-sm fve:tabular-nums"
    >
      {rows === null
        ? messages.label('label.analysis.caption-whole', { seconds: time })
        : messages.label('label.analysis.caption', {
            count: rows,
            seconds: time,
          })}
    </div>
  );
}
