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

/** Whether an ISO-8601 duration is zero (`PT0S`, `P0D`, `-PT0S`). */
export function isZeroDuration(text: unknown): boolean {
  return (
    typeof text === 'string' &&
    /^[+-]?P(?:T)?(?:0+[YMWDHS]|T0+[HMS])*$/i.test(text) &&
    !/[1-9]/.test(text)
  );
}
