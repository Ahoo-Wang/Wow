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

import { CommandResultStatus, type RefusedResult, Stage } from './wire.js';

/** The `CommandResult` format version this client reads (`CommandResult.FORMAT`, internal). */
export const COMMAND_RESULT_FORMAT = 1;

/** Context or subscription name grammar matching Kotlin `WaitHeader.isName`. */
const HOP_NAME = /^[A-Za-z0-9_.-]+$/;

const INT32_MIN = -2_147_483_648;
const INT32_MAX = 2_147_483_647;
const INT64_MIN = -9_223_372_036_854_775_808;
const INT64_MAX_EXCLUSIVE = 9_223_372_036_854_775_808;

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function isNonBlankString(value: unknown): value is string {
  return typeof value === 'string' && value.trim().length > 0;
}

/**
 * Whether `value` is the ref of a result of `status`. Only a command that did
 * not succeed may name no aggregate id, refused before one was chosen: one
 * that succeeded has it, and without it the result says nothing.
 */
function isCommandRef(value: unknown, status: string): boolean {
  if (!isRecord(value)) return false;
  const { type, tenantId, id } = value;
  if (
    !isRecord(type) ||
    !isNonBlankString(type.context) ||
    !isNonBlankString(type.name) ||
    !isNonBlankString(tenantId)
  ) {
    return false;
  }
  if (id === undefined || id === null) {
    return status !== CommandResultStatus.SUCCEEDED;
  }
  return isNonBlankString(id) && id !== '(none)';
}

function isHopShape(value: unknown): boolean {
  if (!isRecord(value)) return false;
  const { stage, context, subscription } = value;
  if (typeof stage !== 'string') return false;
  if (
    context !== undefined &&
    context !== null &&
    (typeof context !== 'string' || !HOP_NAME.test(context))
  ) {
    return false;
  }
  if (stage === Stage.HANDLED) {
    return typeof subscription === 'string' && HOP_NAME.test(subscription);
  }
  if (stage === Stage.ACCEPTED || stage === Stage.COMMITTED) {
    return subscription === undefined || subscription === null;
  }
  return (
    subscription === undefined ||
    subscription === null ||
    isNonBlankString(subscription)
  );
}

function isFunctionInfoShape(value: unknown): boolean {
  if (!isRecord(value)) return false;
  const { kind, context, processor, name } = value;
  return (
    typeof kind === 'string' &&
    isNonBlankString(context) &&
    isNonBlankString(processor) &&
    isNonBlankString(name)
  );
}

function isViolationShape(value: unknown): boolean {
  if (!isRecord(value)) return false;
  return (
    typeof value.path === 'string' &&
    typeof value.code === 'string' &&
    typeof value.message === 'string'
  );
}

function isErrorInfoShape(value: unknown): boolean {
  if (!isRecord(value)) return false;
  const { code, message, violations, extensions } = value;
  return (
    isNonBlankString(code) &&
    typeof message === 'string' &&
    (violations === undefined ||
      (Array.isArray(violations) && violations.every(isViolationShape))) &&
    (extensions === undefined || isRecord(extensions))
  );
}

function isTransformedFromShape(value: unknown): boolean {
  if (!isRecord(value)) return false;
  const { command, aggregateId } = value;
  return (
    isNonBlankString(command) &&
    (aggregateId === undefined ||
      aggregateId === null ||
      isNonBlankString(aggregateId))
  );
}

/**
 * Whether `value` is a readable {@link RefusedResult} of
 * {@link COMMAND_RESULT_FORMAT} (internal): carries the required structural
 * members and core `CommandResult` invariants (`ref`, `hop`, `function`,
 * `error`/status consistency, and `chainEnded`/`pending` consistency),
 * allowing an unassigned `ref.id` (`null` or absent) unless it succeeded.
 */
export function isReadableResult(value: unknown): value is RefusedResult {
  if (!isRecord(value)) return false;
  const {
    format,
    commandId,
    requestId,
    correlationId,
    status,
    ref,
    hop,
    function: fn,
    version,
    duplicate,
    results,
    derived,
    signalTime,
    transformedFrom,
    error,
    chainEnded,
    pending,
  } = value;
  if (format !== undefined && format !== COMMAND_RESULT_FORMAT) return false;
  if (
    !isNonBlankString(commandId) ||
    typeof requestId !== 'string' ||
    typeof correlationId !== 'string' ||
    typeof status !== 'string' ||
    // JS JSON.parse rounds integers past 2^53 (and 1.0 equals 1); bound to signed int64 range.
    typeof signalTime !== 'number' ||
    !Number.isInteger(signalTime) ||
    signalTime < INT64_MIN ||
    signalTime >= INT64_MAX_EXCLUSIVE ||
    !isCommandRef(ref, status) ||
    !isHopShape(hop) ||
    !isFunctionInfoShape(fn)
  ) {
    return false;
  }
  if (
    version !== undefined &&
    version !== null &&
    (typeof version !== 'number' ||
      !Number.isInteger(version) ||
      version < INT32_MIN ||
      version > INT32_MAX)
  ) {
    return false;
  }
  if (duplicate !== undefined && typeof duplicate !== 'boolean') return false;
  if (
    results !== undefined &&
    (!isRecord(results) || !Object.values(results).every(item => item !== null))
  ) {
    return false;
  }
  if (
    transformedFrom !== undefined &&
    transformedFrom !== null &&
    !isTransformedFromShape(transformedFrom)
  ) {
    return false;
  }
  if (
    derived !== undefined &&
    (!Array.isArray(derived) ||
      !derived.every(item => typeof item === 'string'))
  ) {
    return false;
  }
  const hasError = error !== undefined && error !== null;
  if (hasError && !isErrorInfoShape(error)) return false;
  if (status === CommandResultStatus.SUCCEEDED && hasError) return false;
  if (
    (status === CommandResultStatus.REJECTED ||
      status === CommandResultStatus.FAILED) &&
    !hasError
  ) {
    return false;
  }
  if (chainEnded !== undefined && typeof chainEnded !== 'boolean') return false;
  if (
    pending !== undefined &&
    (!Array.isArray(pending) || !pending.every(isHopShape))
  ) {
    return false;
  }
  const hasPending = Array.isArray(pending) && pending.length > 0;
  if ((chainEnded === true) !== hasPending) return false;
  return true;
}
