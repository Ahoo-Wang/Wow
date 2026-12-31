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

// A query, a fragment, and what a browser drops from an address, or reads as a
// slash, before it looks for a host: `/\t/host` and `/\\host` are `//host`.
// `\p{White_Space}`, not `\s`, which adds U+FEFF: the servers' rule does not.
const FORBIDDEN = /[?#\\\p{White_Space}\p{Cc}]/u;

// A `.` or `..` segment, its dots percent-encoded or not, with or without `;`
// matrix parameters: whoever resolves it sends to another path than the listed.
const DOT_SEGMENT = /\/(?:\.|%2e){1,2}(?:[/;]|$)/i;

/**
 * A dataset entry's path as the client sends to it: one on the service's own
 * base address, starting with a single `/`. An entry comes from a service's
 * answer, and the request carries the caller's credentials, so a path that
 * names a host of its own (a scheme, `//host`) or leads out of itself (a dot
 * segment) is refused, and nothing is sent. The servers hold the same rule; the
 * shared table `same-origin-paths.json` keeps them equal.
 */
export function servicePath(path: unknown, name: string): string {
  if (typeof path !== 'string' || path.trim() === '')
    throw new WowRequestError(`${name} must be a non-empty string.`);
  if (
    !path.startsWith('/') ||
    path.startsWith('//') ||
    path.includes('://') ||
    FORBIDDEN.test(path) ||
    DOT_SEGMENT.test(path)
  )
    throw new WowRequestError(
      `${name} must be a path of the service, starting with a single "/", without a dot segment, "://", "?", "#", "\\", white space or a control character: nothing was sent.`,
    );
  return path;
}
