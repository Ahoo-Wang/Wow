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

import type {
  Components,
  HTTPMethod,
  Operation,
  Parameter,
  PathItem,
  Paths,
  Reference,
  Response,
  Responses,
  Schema,
} from '@ahoo-wang/fetcher-openapi';
import { compareNames } from '../naming/order';
import { extractParameter, extractResponse } from './components';
import { isReference, refuseReference } from './references';
import { extractResponseJsonSchema } from './responses';
import { isPrimitive, resolvePrimitiveType } from './schemas';

/**
 * Represents an HTTP method and its associated operation.
 */
export interface MethodOperation {
  /** The HTTP method */
  method: HTTPMethod;
  /** The OpenAPI operation */
  operation: Operation;
}

export interface OperationEndpoint extends MethodOperation {
  path: string;
  /** The parameters its path item holds for every operation of the path. */
  sharedParameters?: (Parameter | Reference)[];
}

export function operationEndpointComparator(
  left: OperationEndpoint,
  right: OperationEndpoint,
): number {
  if (left.operation.operationId && right.operation.operationId) {
    return compareNames(
      left.operation.operationId,
      right.operation.operationId,
    );
  }
  if (left.path && right.path) {
    return compareNames(left.path, right.path);
  }
  if (left.method && right.method) {
    return compareNames(left.method, right.method);
  }
  return 0;
}

/**
 * Every operation of the paths, with the parameters of its path.
 *
 * @param paths - The OpenAPI paths object
 * @returns The operations, sorted
 * @throws GeneratorError for the paths, a path item, an operation or its tags
 * written as a reference: the operations, or the clients that hold them, are
 * elsewhere
 */
export function extractOperationEndpoints(
  paths: Paths,
): Array<OperationEndpoint> {
  refuseReference(paths, 'paths');
  const operationEndpoints: OperationEndpoint[] = [];
  for (const [path, pathItem] of Object.entries(paths)) {
    // An extension among the paths holds whatever it likes.
    if (path.startsWith('x-')) continue;
    refuseReference(pathItem, 'path item');
    for (const { method, operation } of extractOperations(pathItem)) {
      refuseReference(operation, 'operation');
      refuseReference(operation.tags, 'tags');
      operationEndpoints.push({
        method,
        operation,
        path,
        sharedParameters: pathItem.parameters,
      });
    }
  }
  return operationEndpoints.sort(operationEndpointComparator);
}

/**
 * Extracts all operations from a path item.
 * @param pathItem - The OpenAPI path item
 * @returns Array of method-operation pairs
 */
export function extractOperations(pathItem: PathItem): MethodOperation[] {
  return [
    { method: 'get', operation: pathItem.get },
    { method: 'put', operation: pathItem.put },
    { method: 'post', operation: pathItem.post },
    { method: 'delete', operation: pathItem.delete },
    { method: 'options', operation: pathItem.options },
    { method: 'head', operation: pathItem.head },
    { method: 'patch', operation: pathItem.patch },
    { method: 'trace', operation: pathItem.trace },
  ].filter(({ operation }) => operation !== undefined) as Array<{
    method: HTTPMethod;
    operation: Operation;
  }>;
}

/**
 * Picks the status code of an operation's success response: `200`, else the
 * lowest other 2xx code, else `2XX`.
 *
 * @param operation - The OpenAPI operation
 * @returns The status code key, or undefined when no 2xx response is declared
 * @throws GeneratorError for responses written as a reference
 */
export function okResponseStatus(operation: Operation): string | undefined {
  refuseReference(operation.responses, 'responses');
  const statuses = Object.keys(operation.responses ?? {});
  if (statuses.includes('200')) return '200';
  const exact = statuses.filter(status => /^2\d\d$/.test(status)).sort();
  if (exact.length > 0) return exact[0];
  return statuses.find(status => status.toUpperCase() === '2XX');
}

/**
 * A key of `Responses` that names a response, a status code or `default`,
 * rather than an `x-` extension. It is typed from the map itself, so it is a
 * plain `string` where fetcher-openapi keys `Responses` by `string`, and its
 * status code key where it keys the map by that.
 */
type ResponseKey = Extract<Exclude<keyof Responses, `x-${string}`>, string>;

/**
 * Extracts the success response from an operation: `200`, else the lowest
 * other 2xx response, else `2XX`.
 * @param operation - The OpenAPI operation
 * @param components - Optional components used to resolve response references
 * @returns The success response or undefined if not found
 * @throws GeneratorError for a reference that is not followed
 */
export function extractOkResponse(
  operation: Operation,
  components?: Components,
): Response | undefined {
  const status = okResponseStatus(operation);
  // Every status `okResponseStatus` picks is a 2xx code, so a response key.
  const response = status
    ? operation.responses[status as ResponseKey]
    : undefined;
  return isReference(response)
    ? extractResponse(response, components ?? {})
    : response;
}

/**
 * Extracts the JSON schema from the OK response of an operation.
 * @param operation - The OpenAPI operation
 * @param components - Optional components used to resolve response references
 * @returns The JSON schema from the OK response or undefined if not found
 */
export function extractOperationOkResponseJsonSchema(
  operation: Operation,
  components?: Components,
): Schema | Reference | undefined {
  const okResponse = extractOkResponse(operation, components);
  return extractResponseJsonSchema(okResponse);
}

/**
 * Extracts the parameters of an operation, references resolved, in document
 * order: those of its path first, each of which one of its own with the same
 * name and location replaces.
 * @param endpoint - The operation
 * @param components - The OpenAPI components object used to resolve references
 * @returns The parameters
 * @throws GeneratorError for a reference that is not followed
 */
export function extractParameters(
  { operation, sharedParameters }: OperationEndpoint,
  components: Components,
): Parameter[] {
  const resolve = (parameters?: (Parameter | Reference)[] | null) => {
    refuseReference(parameters, 'parameters');
    // YAML reads an empty key as null.
    return (parameters ?? []).map(parameter =>
      isReference(parameter)
        ? extractParameter(parameter, components)
        : parameter,
    );
  };
  const shared = resolve(sharedParameters);
  const own = resolve(operation.parameters);
  if (shared.length === 0) return own;
  return [
    ...new Map(
      [...shared, ...own].map(parameter => [
        `${parameter.in}:${parameter.name}`,
        parameter,
      ]),
    ).values(),
  ];
}

/**
 * Orders path parameters as the path holds them, whatever order the document
 * lists them in: `/cart/{id}/{customerId}` gives `id`, then `customerId`.
 * A method takes them in this order, so a route that gains a variable keeps
 * the arguments before it where they were. Parameters the path does not
 * hold keep their order, after the others.
 *
 * @param path - The route, with `{name}` variables
 * @param parameters - Its path parameters
 * @returns A new array, sorted
 */
export function inPathOrder<P extends Pick<Parameter, 'name'>>(
  path: string,
  parameters: readonly P[],
): P[] {
  const position = (parameter: P) => {
    const index = path.indexOf(`{${parameter.name}}`);
    return index < 0 ? Number.MAX_SAFE_INTEGER : index;
  };
  return [...parameters].sort((a, b) => position(a) - position(b));
}

const DEFAULT_PATH_PARAMETER_TYPE = 'string';

/**
 * Resolves the type of a path parameter.
 * @param parameter - The path parameter to resolve the type for
 * @returns The resolved primitive type as a string, or the default path parameter type if the schema is missing,
 *          is a reference, lacks a type, or the type is not primitive
 */
export function resolvePathParameterType(parameter: Parameter): string {
  if (
    !parameter.schema ||
    isReference(parameter.schema) ||
    !parameter.schema.type ||
    !isPrimitive(parameter.schema.type)
  ) {
    return DEFAULT_PATH_PARAMETER_TYPE;
  }
  return resolvePrimitiveType(parameter.schema.type);
}
