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
import { problemText } from "@ahoo-wang/wow-console-kit";
import type { TopologyRecord } from "./topologyGraph.ts";
import type { TopologyContextRead, TopologyService } from "./topologyService.ts";

/** The topology page's read of the estate, as the page holds it. */
export interface TopologyEstate {
  records: TopologyRecord[];
  /** Per-context freshness from `GET /ops/topology-reads` on the answering ops node. */
  reads: TopologyContextRead[];
  /** True when the freshness endpoint failed so the map is shown without last-read times. */
  readsUnavailable: boolean;
  /** The read stopped at its bound: the records are the first ones by name (#9105). */
  cut: boolean;
  /** The last read failed: what it would have found is not known, and `records` are those of the read before it. */
  readFailed: boolean;
  loading: boolean;
  /** Reads the estate again, stopping a read still running. */
  load: () => Promise<void>;
  /** Whether the page is still mounted, for a handler that awaits past it. */
  mountedRef: { readonly current: boolean };
}

async function readFreshness(
  topology: TopologyService,
  signal: AbortSignal,
): Promise<{ reads: TopologyContextRead[]; unavailable: boolean }> {
  if (!topology.reads) {
    return { reads: [], unavailable: false };
  }
  try {
    return { reads: await topology.reads(signal), unavailable: false };
  } catch {
    return { reads: [], unavailable: true };
  }
}

/**
 * Reads the estate when the page opens and on `load`, fetching snapshot topologies and per-context freshness in
 * parallel. If freshness fails, the map is still shown with `readsUnavailable = true`. A newer read, or leaving the
 * page, stops the requests an older read has not sent; only the newest read's answer is kept.
 */
export function useTopologyRead(
  topology: TopologyService,
  failed: (detail: string | null) => void,
): TopologyEstate {
  const [records, setRecords] = useState<TopologyRecord[]>([]);
  const [reads, setReads] = useState<TopologyContextRead[]>([]);
  const [readsUnavailable, setReadsUnavailable] = useState(false);
  const [cut, setCut] = useState(false);
  const [readFailed, setReadFailed] = useState(false);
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

  const startFreshness = useCallback(
    (seq: number, signal: AbortSignal) => {
      void readFreshness(topology, signal).then((freshness) => {
        if (!mountedRef.current || seq !== loadSeqRef.current) return;
        setReads(freshness.reads);
        setReadsUnavailable(freshness.unavailable);
      });
    },
    [topology],
  );

  const load = useCallback(async () => {
    const seq = ++loadSeqRef.current;
    setLoading(true);
    failed(null);
    const signal = startRead();
    startFreshness(seq, signal);
    try {
      const next = await topology.list(signal);
      if (!mountedRef.current || seq !== loadSeqRef.current) return;
      setRecords(next.records);
      setCut(next.cut);
      setReadFailed(false);
    } catch (failure) {
      if (!mountedRef.current || seq !== loadSeqRef.current) return;
      setReadFailed(true);
      failed(problemText(failure));
    } finally {
      if (mountedRef.current && seq === loadSeqRef.current) {
        setLoading(false);
      }
    }
  }, [topology, startRead, startFreshness, failed]);

  useEffect(() => {
    mountedRef.current = true;
    const seq = ++loadSeqRef.current;
    const signal = startRead();
    startFreshness(seq, signal);
    topology
      .list(signal)
      .then((next) => {
        if (!mountedRef.current || seq !== loadSeqRef.current) return;
        setRecords(next.records);
        setCut(next.cut);
        setReadFailed(false);
        failed(null);
      })
      .catch((failure) => {
        if (!mountedRef.current || seq !== loadSeqRef.current) return;
        setReadFailed(true);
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
  }, [topology, startRead, startFreshness, failed]);

  return {
    records,
    reads,
    readsUnavailable,
    cut,
    readFailed,
    loading,
    load,
    mountedRef,
  };
}
