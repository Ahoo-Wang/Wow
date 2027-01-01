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

import { WowProblemError } from "@ahoo-wang/wow-client";

/** The problem `error` came from, itself or among its causes, when a server answered with one. */
function problemOf(error: unknown): WowProblemError | undefined {
  for (let cause = error; cause instanceof Error; cause = cause.cause)
    if (cause instanceof WowProblemError) return cause;
  return undefined;
}

/** Whether `error` is a 404: there is no such thing, or no route that would say. */
export function notFound(error: unknown): boolean {
  return problemOf(error)?.problem.status === 404;
}

/** Whether `error` is the web server's or a gateway's 404 for a route nobody serves: no Wow service gave it a code. */
export function unrouted(error: unknown): boolean {
  return notFound(error) && !problemOf(error)?.serviceCode;
}
