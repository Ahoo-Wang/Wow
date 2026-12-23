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

import { GeneratorError } from '../api/errors';
import type {
  Components,
  Parameter,
  Reference,
  RequestBody,
  Response,
  Schema,
} from '@ahoo-wang/fetcher-openapi';
import { isReference, pointerKeys } from './references';

/** Prefix for OpenAPI components references */
export const COMPONENTS_PREFIX = '#/components/';
/** Reference prefix for parameters components */
export const COMPONENTS_PARAMETERS_REF = `${COMPONENTS_PREFIX}parameters/`;
/** Reference prefix for request bodies components */
export const COMPONENTS_REQUEST_BODIES_REF = `${COMPONENTS_PREFIX}requestBodies/`;
/** Reference prefix for responses components */
export const COMPONENTS_RESPONSES_REF = `${COMPONENTS_PREFIX}responses/`;
/** Reference prefix for schemas components */
export const COMPONENTS_SCHEMAS_REF = `${COMPONENTS_PREFIX}schemas/`;

/**
 * Represents a schema with its key identifier.
 */
export interface KeySchema<T extends Schema | Reference = Schema> {
  /** The schema key */
  key: string;
  /** The schema definition */
  schema: T;
}

/**
 * Extracts the component key from an OpenAPI reference.
 * @param reference - The OpenAPI reference object
 * @returns The component key (last part of the reference path, unescaped)
 */
export function extractComponentKey(reference: Reference): string {
  return pointerKeys(reference.$ref).pop() as string;
}

/**
 * Whether a reference names a component, not a place inside one or elsewhere.
 * @param reference - The reference
 * @param prefix - The place of the components in the document
 */
export function namesComponent(reference: Reference, prefix: string): boolean {
  // The keys: `components`, the kind of component and its own key.
  return (
    reference.$ref.startsWith(prefix) &&
    pointerKeys(reference.$ref).length === 3
  );
}

/**
 * The refusal of a reference that leads to no component of its kind.
 * @param reference - The reference
 * @param kind - What the reference stands for
 * @param prefix - The place of these components in the document
 */
export function unsupportedReference(
  { $ref }: Reference,
  kind: string,
  prefix: string,
): GeneratorError {
  const remedy = $ref.startsWith('#')
    ? `Move the ${kind} to ${prefix}`
    : 'Bundle the document';
  return new GeneratorError(
    'specification',
    `Unsupported ${kind} reference: ${$ref}. ${remedy} or write the ${kind} in place before generation.`,
  );
}

/**
 * Follows a reference, and every one it leads to, to a component.
 *
 * @param reference - The reference
 * @param components - The components of the kind the reference stands for
 * @param prefix - The place of these components in the document
 * @param kind - What the reference stands for: one that leads to no such
 * component is refused, and the message names it so. Left out for a schema,
 * which `resolveReferenceModelInfo` refuses
 * @returns The component; for a schema undefined when there is none
 * @throws GeneratorError for a cyclic reference, or one that is refused
 */
function resolveComponent<T>(
  reference: Reference,
  components: Record<string, T | Reference> | undefined,
  prefix: string,
): T | undefined;
function resolveComponent<T>(
  reference: Reference,
  components: Record<string, T | Reference> | undefined,
  prefix: string,
  kind: string,
): T;
function resolveComponent<T>(
  reference: Reference,
  components: Record<string, T | Reference> | undefined,
  prefix: string,
  kind?: string,
): T | undefined {
  const visited = new Set<string>();
  let current: T | Reference | undefined = reference;
  while (isReference(current)) {
    const followed: Reference = current;
    if (visited.has(followed.$ref)) {
      throw new GeneratorError(
        'specification',
        `Cyclic component reference: ${followed.$ref}`,
      );
    }
    visited.add(followed.$ref);
    current = namesComponent(followed, prefix)
      ? components?.[extractComponentKey(followed)]
      : undefined;
    // A component whose key YAML leaves empty is null: found, and empty.
    if (current === undefined && kind) {
      throw unsupportedReference(followed, kind, prefix);
    }
  }
  return current;
}

/**
 * Extracts a schema from OpenAPI components using a reference.
 * @param reference - The reference to the schema
 * @param components - The OpenAPI components object
 * @returns The schema if found, undefined otherwise
 */
export function extractSchema(
  reference: Reference,
  components: Components,
): Schema | undefined {
  return resolveComponent(
    reference,
    components.schemas,
    COMPONENTS_SCHEMAS_REF,
  );
}

/**
 * Extracts a response from OpenAPI components using a reference.
 * @param reference - The reference to the response
 * @param components - The OpenAPI components object
 * @returns The response
 * @throws GeneratorError for a reference that leads to no component response
 */
export function extractResponse(
  reference: Reference,
  components: Components,
): Response {
  return resolveComponent(
    reference,
    components.responses,
    COMPONENTS_RESPONSES_REF,
    'response',
  );
}

/**
 * Extracts a request body from OpenAPI components using a reference.
 * @param reference - The reference to the request body
 * @param components - The OpenAPI components object
 * @returns The request body
 * @throws GeneratorError for a reference that leads to no component request
 * body
 */
export function extractRequestBody(
  reference: Reference,
  components: Components,
): RequestBody {
  return resolveComponent(
    reference,
    components.requestBodies,
    COMPONENTS_REQUEST_BODIES_REF,
    'request body',
  );
}

/**
 * Extracts a parameter from OpenAPI components using a reference.
 * @param reference - The reference to the parameter
 * @param components - The OpenAPI components object
 * @returns The parameter
 * @throws GeneratorError for a reference that leads to no component parameter
 */
export function extractParameter(
  reference: Reference,
  components: Components,
): Parameter {
  return resolveComponent(
    reference,
    components.parameters,
    COMPONENTS_PARAMETERS_REF,
    'parameter',
  );
}

/**
 * Creates a KeySchema object from a reference and components.
 * @param reference - The reference to the schema
 * @param components - The OpenAPI components object
 * @returns A KeySchema containing the key and resolved schema
 */
export function keySchema(
  reference: Reference,
  components: Components,
): KeySchema {
  const componentKey = extractComponentKey(reference);
  return {
    key: componentKey,
    schema: extractSchema(reference, components)!,
  };
}
