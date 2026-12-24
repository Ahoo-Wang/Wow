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
  MediaType,
  Reference,
  Response,
  Schema,
} from '@ahoo-wang/fetcher-openapi';
import { refuseReference } from './references';

/** The media type of JSON. */
export const APPLICATION_JSON = 'application/json';

/** The media type of a server-sent event stream. */
export const TEXT_EVENT_STREAM = 'text/event-stream';

/**
 * The media type part of a content type, without parameters and in lower
 * case: `application/json;charset=UTF-8` → `application/json`.
 */
export function mediaTypeOf(contentType: string): string {
  return contentType.split(';')[0].trim().toLowerCase();
}

/**
 * Tells whether a content type carries JSON: `application/json`, or any
 * `+json` type such as `application/hal+json` or `application/problem+json`,
 * with or without parameters.
 */
export function isJsonContentType(contentType: string): boolean {
  const mediaType = mediaTypeOf(contentType);
  return (
    mediaType === APPLICATION_JSON ||
    /^application\/[^/]+\+json$/.test(mediaType)
  );
}

/**
 * Tells whether a content type is text other than an event stream.
 */
export function isTextContentType(contentType: string): boolean {
  const mediaType = mediaTypeOf(contentType);
  return mediaType.startsWith('text/') && mediaType !== TEXT_EVENT_STREAM;
}

/**
 * Finds the key and media type entry of a content map that matches, preferring
 * an exact key.
 *
 * @throws GeneratorError for a content map written as a reference
 */
export function findMediaTypeEntry(
  content: Record<string, MediaType> | undefined,
  exact: string,
  matches: (contentType: string) => boolean = contentType =>
    mediaTypeOf(contentType) === exact,
): readonly [string, MediaType] | undefined {
  refuseReference(content, 'content');
  if (!content) return undefined;
  if (content[exact]) return [exact, content[exact]];
  const key = Object.keys(content).find(matches);
  return key === undefined ? undefined : [key, content[key]];
}

/**
 * Finds the entry of a content map that matches, preferring an exact key.
 *
 * @param content - The content map of a request body or a response
 * @param exact - The content type to prefer as written
 * @param matches - What else qualifies
 * @returns The media type object, or undefined
 * @throws GeneratorError for a content map written as a reference
 */
export function findMediaType(
  content: Record<string, MediaType> | undefined,
  exact: string,
  matches?: (contentType: string) => boolean,
): MediaType | undefined {
  return findMediaTypeEntry(content, exact, matches)?.[1];
}

/**
 * The schema of the entry {@link findMediaType} finds.
 *
 * @throws GeneratorError for a content map or a media type written as a
 * reference
 */
export function findContentSchema(
  content: Record<string, MediaType> | undefined,
  exact: string,
  matches?: (contentType: string) => boolean,
): Schema | Reference | undefined {
  const mediaType = findMediaType(content, exact, matches);
  refuseReference(mediaType, 'media type');
  return mediaType?.schema;
}

/**
 * Extracts the JSON schema of a response: `application/json` or any `+json`
 * type, with or without parameters.
 * @param response - The response object
 * @returns The JSON schema from the response content or undefined if not found
 */
export function extractResponseJsonSchema(
  response?: Response,
): Schema | Reference | undefined {
  return findContentSchema(
    response?.content,
    APPLICATION_JSON,
    isJsonContentType,
  );
}

export function extractResponseEventStreamSchema(
  response?: Response,
): Schema | Reference | undefined {
  return findContentSchema(response?.content, TEXT_EVENT_STREAM);
}

export function extractResponseWildcardSchema(
  response?: Response,
): Schema | Reference | undefined {
  return findContentSchema(response?.content, '*/*');
}

/**
 * Tells whether a response carries text other than an event stream, such as
 * `text/plain`.
 */
export function hasTextResponse(response?: Response): boolean {
  return Object.keys(response?.content ?? {}).some(isTextContentType);
}
