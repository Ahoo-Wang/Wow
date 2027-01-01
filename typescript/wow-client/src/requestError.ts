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
 * A request refused by the client before anything was sent — a missing
 * aggregate id or path variable, an illegal scope id or header, or a body
 * JSON cannot write — or by a request interceptor of its fetcher, which throws
 * one only while nothing was sent: it reaches the caller as itself, and a
 * command it stopped is not reported as one that may have committed.
 * Extends `TypeError` so callers catching `TypeError` keep working, while carrying its own `name` (`'WowRequestError'`) so callers such
 * as the view engine can tell it apart from fetch's own network `TypeError`
 * without importing `wow-client` (#10573).
 */
export class WowRequestError extends TypeError {
  override readonly name = 'WowRequestError';
}

/**
 * Whether `error` is a {@link WowRequestError}.
 *
 * @param error - What a request or handler failed with
 */
export function isWowRequestError(error: unknown): error is WowRequestError {
  return error instanceof WowRequestError;
}
