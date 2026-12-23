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

import type { NumberFormat } from '../../model/index.js';
import { floored, numberFormatter } from '../../runtime/reading/numbers.js';

/**
 * A difference of two percentages as the points between them, signed —
 * -0.144 is 「-14.4」 — to the decimals the percentage is written with, and
 * at least one; one too small for them 「<+0.1」, as a percentage is.
 */
export function formatPoints(
  delta: number,
  format: NumberFormat | undefined,
  locale: string | undefined,
): string {
  if (!Number.isFinite(delta)) return '—';
  const written =
    (format && numberFormatter(format, locale))?.resolvedOptions()
      .maximumFractionDigits ?? 0;
  const digits = Math.min(4, Math.max(1, written));
  const formatter = numberFormatter(
    {
      minimumFractionDigits: digits,
      maximumFractionDigits: digits,
      signDisplay: 'exceptZero',
    },
    locale,
  );
  return formatter ? floored(delta * 100, formatter, 1) : String(delta * 100);
}

/**
 * A number format written short: the same style, currency or unit, in the
 * language's own compact notation — 万 and 亿 in Chinese, K, M and B in
 * English, which is what Intl's `compact` already knows — to three
 * significant digits, as Metabase writes it: 10,230 reads 「1.02万」 and
 * `10.2K`, and 49,818 beside 50,000 reads 「4.98万」 beside 「5万」 — one
 * decimal made them 「1万」 and 「5万」, and a week of 4.9万s hid its ups
 * and downs (audit P1-4). No zero is added to reach three (「5万」, not
 * 「5.00万」), and none is invented either: a whole part longer than three
 * digits is written whole (`morePrecision`), so 4,885 reads 「4,885」 and
 * 12,345,678 「1,235万」 rather than 「4,890」 and 「1,230万」. The whole
 * part is grouped as every other number on the page is — Chinese has no
 * short word below 万, and 4,880 was the one 「4880」 beside the table's
 * 「4,880」 (audit P2-3) — unless the format says its numbers are names
 * that take no grouping. What the format said about decimals is dropped,
 * since it was said about the whole number: two fraction digits on a
 * compact figure would ask for 「1110.00万」.
 */
export function compactFormat(format: NumberFormat | undefined): NumberFormat {
  const short: NumberFormat = { ...format };
  delete short.minimumSignificantDigits;
  delete short.maximumSignificantDigits;
  // `roundingPriority` is ES2023's; the Intl types this builds against
  // predate it, and every engine the package runs on reads it.
  const compact: NumberFormat & { roundingPriority: 'morePrecision' } = {
    ...short,
    notation: 'compact',
    // `true` is 「always」: compact's own default groups nothing under five
    // digits.
    useGrouping: format?.useGrouping ?? true,
    minimumSignificantDigits: 1,
    maximumSignificantDigits: 3,
    // Both fraction ends said, and said as none: what follows the point is
    // the significant digits' to give. An older ICU (Node 20's) keeps a
    // currency's two minimum decimals unless the minimum is spelled out —
    // it wrote 「¥1110.0万」. An engine without `roundingPriority` reads
    // the significant digits alone: the same figure, short of the rare
    // whole part longer than three.
    minimumFractionDigits: 0,
    maximumFractionDigits: 0,
    roundingPriority: 'morePrecision',
  };
  return compact;
}
