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

import type { MessageFormatters } from './MessagesProvider.js';

/** The one character that says a number is not exact. */
const APPROXIMATELY = '≈';

/**
 * The words of an estimated number, marked 「≈」 — once: a derived metric's
 * text already carries the mark on the operand that is estimated.
 */
export function estimatedTitle(words: string): string {
  return isEstimatedTitle(words) ? words : `${APPROXIMATELY} ${words}`;
}

/**
 * Whether a title says its number is estimated. Every title is composed by
 * `columnTitle`, which marks exactly those, so a drawing that holds a title
 * need not be handed the column as well.
 */
export function isEstimatedTitle(title: string | undefined): boolean {
  return title?.includes(APPROXIMATELY) === true;
}

/**
 * The analyst's own words standing where the titles of what is measured
 * would — an axis title, a funnel's stage — marked when any of those is.
 */
export function wordsFor(
  words: string,
  titles: readonly (string | undefined)[],
): string {
  return titles.some(isEstimatedTitle) ? estimatedTitle(words) : words;
}

/** `typed`, as `wordsFor` marks it, or the title itself where none is. */
export function typedOr(
  typed: string | undefined,
  title: string | undefined,
): string | undefined {
  return typed === undefined ? title : wordsFor(typed, [title]);
}

/**
 * What a chart says over itself of the estimated metrics it draws without
 * writing their titles on the plot — a heatmap's cells, a map's regions:
 * 「≈ 耗时 P90 · 近似值」, a line each.
 */
export function estimateNotes(
  messages: MessageFormatters,
  titles: readonly (string | undefined)[],
): string[] {
  return [...new Set(titles)].flatMap(title =>
    title !== undefined && isEstimatedTitle(title)
      ? [`${title} · ${messages.label('label.analysis.approximate')}`]
      : [],
  );
}
