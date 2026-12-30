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

import { describe, expect, it, vi } from 'vitest';
import {
  loadResource,
  loadHttpResource,
  loadFile,
  redactLocation,
} from '../../src/input/resources';
import { readFile } from 'fs';

// Mock fs.readFile
vi.mock('fs', () => ({
  readFile: vi.fn(),
}));

// Mock global fetch
const mockFetch = vi.fn();
global.fetch = mockFetch;

const mockReadFile = vi.mocked(readFile);

/** Makes `readFile` call back with `error` or `content`. */
function readFileAnswers(error: Error | null, content: string): void {
  const answer = (
    _path: string,
    _encoding: string,
    callback: (error: Error | null, content: string) => void,
  ) => callback(error, content);
  mockReadFile.mockImplementation(answer as typeof readFile);
}

describe('resources', () => {
  describe('loadResource', () => {
    it('should call loadHttpResource for HTTP URLs', async () => {
      const url = 'https://example.com/api.json';
      const content = '{ "test": "data" }';
      mockFetch.mockResolvedValue({
        ok: true,
        text: () => Promise.resolve(content),
      } as Response);

      const result = await loadResource(url);
      expect(result).toBe(content);
      expect(mockFetch).toHaveBeenCalledWith(url, {
        headers: undefined,
        signal: expect.any(AbortSignal),
      });
    });

    it('should call loadFile for file paths', async () => {
      const path = '/path/to/file.json';
      const content = '{ "test": "data" }';
      readFileAnswers(null, content);

      const result = await loadResource(path);
      expect(result).toBe(content);
      expect(mockReadFile).toHaveBeenCalledWith(
        path,
        'utf-8',
        expect.any(Function),
      );
    });
  });

  describe('loadHttpResource', () => {
    it('should fetch and return text content', async () => {
      const url = 'https://example.com/api.json';
      const content = '{ "test": "data" }';
      mockFetch.mockResolvedValue({
        ok: true,
        text: () => Promise.resolve(content),
      } as Response);

      const result = await loadHttpResource(url, {
        headers: { Authorization: 'Bearer token' },
      });
      expect(result).toBe(content);
      expect(mockFetch).toHaveBeenCalledWith(url, {
        headers: { Authorization: 'Bearer token' },
        signal: expect.any(AbortSignal),
      });
    });

    it('should throw error if fetch fails', async () => {
      const url = 'https://example.com/api.json';
      const error = new Error('Network error');
      mockFetch.mockRejectedValue(error);

      await expect(loadHttpResource(url)).rejects.toThrow('Network error');
    });

    it('names the underlying cause Node hides behind "fetch failed"', async () => {
      mockFetch.mockRejectedValue(
        new TypeError('fetch failed', {
          cause: new Error('getaddrinfo ENOTFOUND nonexistent.invalid'),
        }),
      );

      await expect(
        loadHttpResource('https://nonexistent.invalid/v3/api-docs'),
      ).rejects.toThrow(
        'fetch failed (getaddrinfo ENOTFOUND nonexistent.invalid)',
      );
    });

    it('fails on a response outside 2xx instead of parsing an error page', async () => {
      const text = vi.fn();
      mockFetch.mockResolvedValue({
        ok: false,
        status: 401,
        statusText: 'Unauthorized',
        text,
      } as unknown as Response);

      await expect(
        loadHttpResource('https://example.com/v3/api-docs'),
      ).rejects.toThrow('HTTP 401 Unauthorized');
      expect(text).not.toHaveBeenCalled();
    });

    it('abandons a request after the timeout', async () => {
      mockFetch.mockImplementation(
        (_url: string, init: RequestInit) =>
          new Promise((_resolve, reject) => {
            init.signal!.addEventListener('abort', () =>
              reject(init.signal!.reason),
            );
          }),
      );

      await expect(
        loadHttpResource('https://example.com/v3/api-docs', { timeoutMs: 10 }),
      ).rejects.toThrow('no response within 10 ms');
    });

    it('rejects responses that exceed maxBytes by Content-Length or streamed body (#9889)', async () => {
      const cancel = vi.fn().mockRejectedValue(new Error('cancel failed'));
      mockFetch.mockResolvedValue({
        ok: true,
        status: 200,
        headers: new Headers({ 'content-length': '100' }),
        body: { cancel },
      } as unknown as Response);
      await expect(
        loadHttpResource('https://example.com/manifest.json', { maxBytes: 10 }),
      ).rejects.toThrow('response exceeds maximum size of 10 bytes');
      expect(cancel).toHaveBeenCalled();

      const streamCancel = vi
        .fn()
        .mockRejectedValue(new Error('cancel failed'));
      const releaseLock = vi.fn();
      mockFetch.mockResolvedValue({
        ok: true,
        status: 200,
        headers: new Headers(),
        body: {
          getReader: () => ({
            read: vi
              .fn()
              .mockResolvedValueOnce({
                done: false,
                value: new TextEncoder().encode('123456'),
              })
              .mockResolvedValueOnce({
                done: false,
                value: new TextEncoder().encode('789012'),
              }),
            cancel: streamCancel,
            releaseLock,
          }),
        },
      } as unknown as Response);
      await expect(
        loadHttpResource('https://example.com/manifest.json', { maxBytes: 10 }),
      ).rejects.toThrow('response exceeds maximum size of 10 bytes');
      expect(streamCancel).toHaveBeenCalled();
      expect(releaseLock).toHaveBeenCalled();

      mockFetch.mockResolvedValue({
        ok: true,
        status: 200,
        headers: new Headers(),
        text: async () => '01234567890',
      } as unknown as Response);
      await expect(
        loadHttpResource('https://example.com/manifest.json', { maxBytes: 10 }),
      ).rejects.toThrow('response exceeds maximum size of 10 bytes');

      const okStream = new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(new TextEncoder().encode('{"ok":true}'));
          controller.close();
        },
      });
      mockFetch.mockResolvedValue({
        ok: true,
        status: 200,
        headers: new Headers(),
        body: okStream,
      } as unknown as Response);
      await expect(
        loadHttpResource('https://example.com/manifest.json', { maxBytes: 32 }),
      ).resolves.toBe('{"ok":true}');
    });
  });

  describe('redactLocation', () => {
    it('strips credentials, query strings, and fragments from http(s) URLs (#9889)', () => {
      expect(
        redactLocation(
          'https://alice:secret@example.com/wow/manifest?token=abc#section',
        ),
      ).toBe('https://example.com/wow/manifest');
      expect(redactLocation('https://[invalid?token=abc')).toBe(
        'https://[invalid',
      );
      expect(redactLocation('./local/manifest.json')).toBe(
        './local/manifest.json',
      );
    });
  });

  describe('loadFile', () => {
    it('should read file and return content', async () => {
      const path = '/path/to/file.json';
      const content = '{ "test": "data" }';
      readFileAnswers(null, content);

      const result = await loadFile(path);
      expect(result).toBe(content);
      expect(mockReadFile).toHaveBeenCalledWith(
        path,
        'utf-8',
        expect.any(Function),
      );
    });

    it('should throw error if file read fails', async () => {
      const path = '/path/to/file.json';
      const error = new Error('File not found');
      readFileAnswers(error, '');

      await expect(loadFile(path)).rejects.toThrow('File not found');
    });
  });
});
