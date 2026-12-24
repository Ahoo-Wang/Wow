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

import type { HTTPMethod, Reference, Schema } from '@ahoo-wang/fetcher-openapi';
import type { ModelInfo } from '../naming/modelInfo';

/**
 * What an OpenAPI document generates, decided before anything is written: every
 * name, file, parameter and kind of body or response, as plain data. It
 * holds no ts-morph node and no operation of the document; the emitters read
 * it, and only they resolve schemas to types, in this order, so the imports
 * of each module come out the way they always have.
 *
 * Files are relative to the output directory.
 */
export interface GenerationModel {
  /** The models, in the order of the document's components. */
  readonly models: readonly ModelDeclaration[];
  /** The API clients, one per tag, sorted by tag name. */
  readonly apiClients: readonly ApiClientModel[];
}

/** What a generation decided, and the warnings it gave on the way. */
export interface Analysis {
  readonly model: GenerationModel;
  /** One line each, in the order they arose. */
  readonly warnings: readonly string[];
}

/** A model: one declaration (and its companions) of a component schema. */
export interface ModelDeclaration {
  /** The component key. */
  readonly key: string;
  /** Its name, and the package path of its file. */
  readonly info: ModelInfo;
  readonly file: string;
  /** The schema as the document has it. */
  readonly schema: Schema | Reference;
}

/** The API client of a tag. */
export interface ApiClientModel {
  readonly tagName: string;
  readonly className: string;
  readonly file: string;
  /** The tag's description, the class's doc comment. */
  readonly description?: string;
  /** In the order of the document's operations, by operation id. */
  readonly methods: readonly ApiMethodModel[];
}

/** A method of an API client: one operation. */
export interface ApiMethodModel {
  readonly name: string;
  readonly httpMethod: HTTPMethod;
  readonly path: string;
  /**
   * The path, query and header parameters, in the order the types resolve:
   * path, then query, then header, each in document order. The method takes
   * the required ones first, then the body if required, then the optional
   * ones, then the body if optional.
   */
  readonly parameters: readonly ParameterModel[];
  readonly body?: BodyModel;
  readonly returns: ReturnModel;
  readonly docs: readonly (string | undefined)[];
}

/** A path, query or header parameter of an API method. */
export interface ParameterModel {
  /** The method's parameter: an identifier. */
  readonly name: string;
  readonly location: 'path' | 'query' | 'header';
  /** The name the request uses. */
  readonly parameterName: string;
  /** Its schema; a parameter without one is a string. */
  readonly schema?: Schema | Reference;
  readonly required: boolean;
}

/** The request body of an API method. */
export interface BodyModel {
  /** The method's parameter: `body`, unless a parameter took the name. */
  readonly name: string;
  readonly required: boolean;
  readonly content: BodyContent;
  /**
   * Explicit `Content-Type` header for non-default bodies (`+json`, `text/*`,
   * single non-wildcard binary); omitted for `application/json`, forms, ranges
   * (`*`), and multi-type `BodyInit`.
   */
  readonly contentType?: string;
}

/**
 * What a body holds:
 *
 * - `json`: the schema's type, with the properties the schema does not
 *   require, and the read-only ones, optional (`PartialBy<Item, 'id'>`);
 * - `formData`: `FormData`; `urlEncoded`: `URLSearchParams`;
 * - `text`: a string; `binary`: whatever a fetch request accepts.
 */
export type BodyContent =
  | {
      readonly kind: 'json';
      readonly schema: Schema | Reference;
      readonly optionalFields: readonly string[];
      /** The write-only properties it requires, which its model declares optional (#9007). */
      readonly requiredFields?: readonly string[];
    }
  | { readonly kind: 'formData' | 'urlEncoded' | 'text' | 'binary' };

/**
 * What an API method returns, read from its success response:
 *
 * - `json`: the schema's type; a response of any media type (`wildcard`)
 *   whose schema resolves to `string` is text;
 * - `eventStream`: a JSON server-sent event stream of the items' type, the
 *   `data` of a `ServerSentEvent` model, or of anything without one;
 * - `text`: a string; `response`: the raw `Response`.
 */
export type ReturnModel =
  | {
      readonly kind: 'json';
      readonly schema: Schema | Reference;
      readonly wildcard: boolean;
    }
  | {
      readonly kind: 'eventStream';
      readonly items?: Reference;
      readonly serverSentEvent: boolean;
    }
  | { readonly kind: 'text' | 'response' };
