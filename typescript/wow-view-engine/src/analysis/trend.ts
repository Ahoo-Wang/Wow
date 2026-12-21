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

/**
 * The least-squares line through the points, the buckets one step apart —
 * which they are, the axis being a timeline. It has no intercept of its
 * own to say, only a height at each bucket. It is fitted through the
 * points `whole` marks, where it is given — a period still under way, or
 * one the question's window cuts short, is no measure of the trend
 * (#9905) — and drawn over them all. A trend with fewer than two whole
 * periods is not drawn (`derivedGap`'s `too-few`).
 */
export function trendLine(
  values: readonly number[],
  whole?: readonly boolean[],
): number[] {
  const fitted = values
    .map((value, index) => ({ index, value }))
    .filter(({ index }) => whole?.[index] !== false);
  const n = fitted.length;
  const meanX = fitted.reduce((sum, point) => sum + point.index, 0) / n;
  const meanY = fitted.reduce((sum, point) => sum + point.value, 0) / n;
  let across = 0;
  let spread = 0;
  for (const { index, value } of fitted) {
    across += (index - meanX) * (value - meanY);
    spread += (index - meanX) ** 2;
  }
  const slope = spread === 0 ? 0 : across / spread;
  return values.map((_value, index) => meanY + slope * (index - meanX));
}
