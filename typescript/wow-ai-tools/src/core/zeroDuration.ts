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

const ZERO =
  /^[+-]?P(?=.*0)(?:0+[YMWD])*(?:T(?=0)(?:0+[HM])*(?:0+(?:[.,]0*)?S)?)?$/i;

/** Whether a duration is zero: `0`, or ISO-8601's `PT0S`, `P0D`, `-PT0.0S`. */
export function isZeroDuration(duration: unknown): boolean {
  return (
    duration === 0 || (typeof duration === 'string' && ZERO.test(duration))
  );
}
