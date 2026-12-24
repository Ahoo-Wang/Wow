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

/** The prefix of every framework code, and of no domain code. */
export const FRAMEWORK_ERROR_PREFIX = 'wow.';

/** The prefix of a problem's `type` that carries a Wow code. */
export const PROBLEM_TYPE_PREFIX = 'urn:wow:error:';

/** What of an answer's body says its code, and whose it is. */
interface CodedBody {
  readonly code?: unknown;
  readonly type?: unknown;
  readonly retry?: unknown;
}

/** What a service writes for a peer's answer without a code: its status alone. */
const RELAYED_STATUS = /^http\.\d{3}$/;

/** The code a Wow service wrote in `body`, a peer's status it passed on included. */
function writtenCodeOf(body: CodedBody): string | undefined {
  const { code, type, retry } = body;
  const named =
    typeof type === 'string' && type.startsWith(PROBLEM_TYPE_PREFIX)
      ? type.slice(PROBLEM_TYPE_PREFIX.length)
      : undefined;
  const read = typeof code === 'string' ? code : named;
  return named !== undefined ||
    typeof retry === 'string' ||
    read?.startsWith(FRAMEWORK_ERROR_PREFIX)
    ? read
    : undefined;
}

/**
 * The Wow code of an answer's `body`, its `code` or else the one its `type`
 * names, where the body shows that a Wow service wrote it (internal): it is a
 * framework one, or stands beside a `type` of Wow's or a `retry`, which every
 * problem of a Wow service carries. Any other is a gateway's own word, which
 * says nothing of what the service did; so is a peer's status that a service
 * passed on (`http.404`). CoSec's own problems carry neither and are taken for
 * a gateway's, its refusals before any route among them.
 *
 * @param body - The JSON object the answer holds
 */
export function serviceCodeOf(body: CodedBody): string | undefined {
  const code = writtenCodeOf(body);
  return code !== undefined && RELAYED_STATUS.test(code) ? undefined : code;
}

/**
 * The code of an answer's `body` (internal). On a 5xx or a 429 it is what a
 * service wrote alone ({@link writtenCodeOf}): a gateway's is read as none
 * (#10541), as the Kotlin client's `Problems` reads it. At any other status
 * it is whatever `code` the body names.
 *
 * @param body - The JSON object the answer holds
 * @param status - The answer's HTTP status
 */
export function codeOf(body: CodedBody, status: number): string | undefined {
  const own = writtenCodeOf(body);
  if (own !== undefined || status >= 500 || status === 429) return own;
  return typeof body.code === 'string' ? body.code : undefined;
}
