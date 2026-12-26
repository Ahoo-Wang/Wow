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
 * `@ahoo-wang/wow-client`: the client of a Wow service's public
 * routes — commands with `Wow-Wait` and their event streams, state reads and
 * traces, the snapshot, event and dataset query routes, the Manifest, and
 * RFC 9457 problems as {@link WowProblemError}s with retry hints. Code
 * `wow-generator` generates from a Manifest builds on it.
 *
 * Build queries with the DSL of `@ahoo-wang/wow-client/dsl`.
 */
export {
  CommandClient,
  type CommandClientOptions,
  type CommandOptions,
  type CommandRequest,
  type CommandRequestPreview,
  type CreateCommandOptions,
  type LifecycleCommand,
  LifecycleCommands,
  previewCommandRequest,
  type TransferOwner,
  type TransferSpace,
} from './commands.js';
export {
  parseJson,
  stringifyJson,
  textNumbersOr,
  type TextNumbers,
  textNumbersBy,
  type TextNumbersByName,
  textNumbersMap,
  type TextNumbersMap,
  type TextNumbersOr,
} from './exactJson.js';
export {
  type DevelopmentCaller,
  developmentCaller,
  developmentCallerHeaders,
  DevelopmentCallerHeaders,
} from './developmentCaller.js';
export {
  parseReadFreshness,
  type QueryOptions,
  type ReadFreshness,
} from './freshness.js';
export {
  formatScope,
  getWowClientOptions,
  newRequestId,
  type RequestOptions,
  setDefaultWowClientOptions,
  setWowClientOptions,
  type TargetScope,
  type WowClientDefaults,
  type WowClientOptions,
  WowHeaders,
} from './http.js';
export {
  type Creation,
  fetchManifest,
  MANIFEST_FEATURES,
  MANIFEST_FORMAT,
  type RoutingCommand,
  type RoutingManifest,
  type RoutingServiceRoute,
} from './manifest.js';
export {
  computedNames,
  isComputed,
  isNullAlternative,
  type ManifestSchemaDefs,
  type ManifestSchemaObject,
  requiredInputNames,
  schemaPartsOf,
} from './manifestSchema.js';
export type * from './manifestTypes.js';
export * from './wire.js';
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
  type AggregateEventLogEntry,
  type AggregateEventLogPage,
  type AggregateEventLogQuery,
  type AggregateEventLogQueryParams,
  buildAggregateEventLogQuery,
  createAggregateEventLogQuery,
  type EventLogQuerySource,
  flattenEventStreams,
} from './eventLog.js';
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
export {
  DatasetClient,
  type DatasetListOptions,
  type DatasetListResult,
  type DatasetOpenResult,
  type DatasetTarget,
} from './datasets.js';
export { textNumbersFromDescriptor } from './descriptorNumbers.js';
export {
  EventQueryClient,
  type StreamOptions,
  type Including,
  QueryModelClient,
  SnapshotQueryClient,
} from './queries.js';
export {
  type AllPagesQuery,
  iterateAll,
  type PagedClient,
  type PagedExecutor,
  type PagedSource,
  readAllPages,
  type ReadAllPagesOptions,
} from './readAllPages.js';
export {
  OwnStateClient,
  StateClient,
  type StateReadOptions,
  type StateReadResult,
  type StateTraceOptions,
} from './state.js';
export { type CommandResultStream } from './streams.js';
export { type Positioned, type StreamResumeOptions } from './queryStreams.js';
export {
  formatHop,
  formatWaitPlan,
  formatWaitTimeout,
  Hop,
  parseHop,
  parseWaitPlan,
  QUERYABLE_SUBSCRIPTION,
  SNAPSHOT_SUBSCRIPTION,
  WaitPlan,
} from './wait.js';
