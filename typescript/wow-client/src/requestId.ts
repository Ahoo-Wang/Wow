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

import { WowRequestError } from './requestError.js';

/**
 * Refuses a `Wow-Request-Id` that HTTP cannot carry unchanged (#11154, matching
 * Kotlin's `RequestIds` in #11023): empty, holding any character outside
 * printable ASCII (`0x20..0x7E`, including `\t`, control characters, and
 * non-ASCII text), or beginning or ending with a space (which `fetch` trims on
 * the wire per RFC 9110 §5.5).
 */
export function checkRequestId(id: string): void {
  const at = id.search(/[^\x20-\x7e]/u);
  let why: string;
  if (id === '') {
    why = 'is empty';
  } else if (at >= 0) {
    why = `holds U+${id.codePointAt(at)!.toString(16).toUpperCase().padStart(4, '0')}`;
  } else if (id.startsWith(' ') || id.endsWith(' ')) {
    why = 'begins or ends with a space';
  } else {
    return;
  }
  // Quote the id only when it cannot break or garble a log line.
  const named =
    id === '' || /[\p{Cc}\p{Cs}\u2028\u2029]/u.test(id)
      ? 'The request id'
      : `The request id '${id}'`;
  throw new WowRequestError(
    `${named} ${why}, which the Wow-Request-Id header does not carry: over HTTP a request id is printable ASCII with no space at either end; nothing was sent.`,
  );
}
