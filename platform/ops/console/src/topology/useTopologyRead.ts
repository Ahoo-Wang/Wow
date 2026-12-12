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

import { useCallback, useEffect, useRef, useState } from "react";
import { problemText } from "@/views/parkedCommands.ts";
import type { TopologyRecord } from "./topologyGraph.ts";
import type { TopologyService } from "./topologyService.ts";

/** The topology page's read of the estate, as the page holds it. */
export interface TopologyEstate {
  records: TopologyRecord[];
  /** The read stopped at its bound: the records are the first ones by name (#9105). */
  cut: boolean;
  loading: boolean;
  /** Reads the estate again, stopping a read still running. */
  load: () => Promise<void>;
  /** Whether the page is still mounted, for a handler that awaits past it. */
  mountedRef: { readonly current: boolean };
}

/**
 * Reads the estate when the page opens and on `load`. A newer read, or leaving
 * the page, stops the requests an older read has not sent; only the newest
 * read's answer is kept. `failed` hears a read's failure (its problem's text),
 * and `null` when a read starts or answers.
 */
export function useTopologyRead(
  topology: TopologyService,
  failed: (detail: string | null) => void,
): TopologyEstate {
  const [records, setRecords] = useState<TopologyRecord[]>([]);
  const [cut, setCut] = useState(false);
  const [loading, setLoading] = useState(true);
  const mountedRef = useRef(true);
  const loadSeqRef = useRef(0);
  const loadAbortRef = useRef<AbortController | null>(null);
  const startRead = useCallback(() => {
    loadAbortRef.current?.abort();
    const controller = new AbortController();
    loadAbortRef.current = controller;
    return controller.signal;
  }, []);

  const load = useCallback(async () => {
    const seq = ++loadSeqRef.current;
    setLoading(true);
    failed(null);
    try {
      const next = await topology.list(startRead());
      if (!mountedRef.current || seq !== loadSeqRef.current) return;
      setRecords(next.records);
      setCut(next.cut);
    } catch (failure) {
      if (!mountedRef.current || seq !== loadSeqRef.current) return;
      failed(problemText(failure));
    } finally {
      if (mountedRef.current && seq === loadSeqRef.current) {
        setLoading(false);
      }
    }
  }, [topology, startRead, failed]);

  useEffect(() => {
    mountedRef.current = true;
    const seq = ++loadSeqRef.current;
    topology
      .list(startRead())
      .then((next) => {
        if (!mountedRef.current || seq !== loadSeqRef.current) return;
        setRecords(next.records);
        setCut(next.cut);
        failed(null);
      })
      .catch((failure) => {
        if (!mountedRef.current || seq !== loadSeqRef.current) return;
        failed(problemText(failure));
      })
      .finally(() => {
        if (mountedRef.current && seq === loadSeqRef.current) {
          setLoading(false);
        }
      });
    return () => {
      mountedRef.current = false;
      loadSeqRef.current += 1;
      loadAbortRef.current?.abort();
    };
  }, [topology, startRead, failed]);

  return { records, cut, loading, load, mountedRef };
}
