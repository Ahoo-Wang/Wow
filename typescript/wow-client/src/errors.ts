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
 * `@ahoo-wang/wow-client/errors`: the error classes ({@link WowProblemError},
 * {@link CommandRejectedError}, {@link CommandFailedError}), their type guards
 * ({@link isWowProblemError}, {@link isCommandRejectedError},
 * {@link isCommandFailedError}, {@link isProblem}), {@link FrameworkErrorCodes},
 * the RFC 9457 problem helpers ({@link readProblem},
 * {@link toWowProblemError}, {@link retryOf}, {@link requestIdOf}), and the
 * cycle-safe cause-chain helpers ({@link httpStatusOf}, {@link problemOf},
 * {@link violationsMessage}, {@link isNotFoundProblem}), and what an error
 * says of its command: {@link mayHaveCommitted}, when its outcome is unknown,
 * {@link settlesCommand}, when its request id is done with, and
 * {@link failedAfterCommand}, that something after it failed.
 *
 * It loads no HTTP client code: no `CommandClient`, no query clients, no
 * Fetcher, and none of the global stream patches
 * `@ahoo-wang/fetcher-eventstream` installs. The classes and helpers are the
 * same bindings as the root entry's, so `instanceof` and {@link requestIdOf}
 * work across both entries.
 */
export {
  failedAfterCommand,
  mayHaveCommitted,
  settlesCommand,
} from './commandOutcome.js';
export {
  type ExtractedWowError,
  extractWowError,
  httpStatusOf,
  type IndexedViolation,
  isNotFoundProblem,
  type PartitionedViolations,
  partitionViolations,
  problemOf,
  violationsMessage,
} from './errorHelpers.js';
export {
  CommandFailedError,
  CommandRejectedError,
  type FrameworkErrorCode,
  FrameworkErrorCodes,
  isCommandFailedError,
  isCommandRejectedError,
  isProblem,
  isWowProblemError,
  type Problem,
  readProblem,
  requestIdOf,
  type RetryAdvice,
  retryOf,
  toWowProblemError,
  WowProblemError,
} from './problem.js';
export { isWowRequestError, WowRequestError } from './requestError.js';
export type { ErrorInfo, RefusedResult, Violation } from './wire.js';
