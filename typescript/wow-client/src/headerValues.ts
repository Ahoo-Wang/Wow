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

/** An HTTP field name: an RFC 9110 token. */
const FIELD_NAME = /^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$/;

/**
 * Refuses, before anything is sent, a header `fetch` would refuse to send or
 * silently alter on the wire (#9883, #11177): a name that is no token, a value
 * holding a control character other than a tab or a code point above U+00FF,
 * or a value beginning or ending with HTTP whitespace (`SP` or `HTAB`, which
 * `fetch` trims per RFC 9110 §5.5). `fetch` throws on unsendable headers
 * before the request leaves, which a sender would otherwise take for a
 * transport failure after sending, an outcome unknown and worth retrying,
 * when every retry fails alike; trimming outer whitespace would silently send
 * a different header value (such as another space id) than the caller passed.
 * Scope ids outside ASCII are sent spelt (`formatScope`); request ids are
 * checked more strictly before manifest lookup (`checkRequestId`, #11154); a
 * space or a caller's header is sent as given, so it must be a value HTTP can
 * carry unchanged.
 */
export function checkHeaderValues(
  headers: Readonly<Record<string, string>>,
): void {
  for (const [name, value] of Object.entries(headers)) {
    if (!FIELD_NAME.test(name)) {
      throw new WowRequestError(
        `The header name ${JSON.stringify(name)} is not a token a request can carry: nothing was sent.`,
      );
    }
    // RFC 9110's field-value: HTAB, visible ASCII, SP and obs-text.
    if (/[^\t\x20-\x7e\x80-\xff]/u.test(value)) {
      throw new WowRequestError(
        `The header ${name} holds a control character or a character beyond Latin-1, which a request cannot carry: nothing was sent.`,
      );
    }
    // RFC 9110 §5.5 / Fetch header normalization trims leading and trailing SP and HTAB.
    if (/^[\t ]|[\t ]$/.test(value)) {
      throw new WowRequestError(
        `The header ${name} begins or ends with HTTP whitespace (a space or tab), which fetch trims on the wire: pass a value without leading or trailing whitespace; nothing was sent.`,
      );
    }
  }
}
