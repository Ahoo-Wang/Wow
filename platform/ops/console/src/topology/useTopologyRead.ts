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

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { ReadFreshness } from "@ahoo-wang/wow-client";
import { problemText } from "@ahoo-wang/wow-console-kit";
import type { TopologyRecord } from "./topologyGraph.ts";
import type {
  TopologyContextRead,
  TopologyRead,
  TopologyReads,
  TopologyService,
} from "./topologyService.ts";

/** The topology page's read of the estate, as the page holds it. */
export interface TopologyEstate {
  records: TopologyRecord[];
  /**
   * Per-context freshness from `GET /ops/topology-reads` on the answering ops node; its `snapshot` is how fresh the
   * snapshots `records` come from were read, once a read said so.
   */
  reads: TopologyReads;
  /** True when the freshness endpoint failed so the map is shown without last-read times. */
  readsUnavailable: boolean;
  /** The read stopped at its bound: the records are the first ones by name (#9105). */
  cut: boolean;
  /**
   * Which contexts there are is not known: the last read failed, and `records` are those of the read before it; or it
   * found none in snapshots that are rebuilding or behind, which may miss some.
   */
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
  const [contextReads, setContextReads] = useState<TopologyContextRead[]>([]);
  const [snapshot, setSnapshot] = useState<ReadFreshness | undefined>();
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
        setContextReads(freshness.reads);
        setReadsUnavailable(freshness.unavailable);
      });
    },
    [topology],
  );

  /** Keeps what the newest read answered, and the freshness it was told with it, if any. */
  const settle = useCallback(
    (next: TopologyRead, freshness: ReadFreshness | undefined) => {
      setRecords(next.records);
      setCut(next.cut);
      setSnapshot(freshness);
      setReadFailed(
        next.records.length === 0 &&
          (freshness === "rebuilding" || freshness === "behind"),
      );
    },
    [],
  );

  const load = useCallback(async () => {
    const seq = ++loadSeqRef.current;
    setLoading(true);
    failed(null);
    const signal = startRead();
    startFreshness(seq, signal);
    let freshness: ReadFreshness | undefined;
    try {
      const next = await topology.list(signal, (reported) => {
        freshness = reported;
      });
      if (!mountedRef.current || seq !== loadSeqRef.current) return;
      settle(next, freshness);
    } catch (failure) {
      if (!mountedRef.current || seq !== loadSeqRef.current) return;
      setReadFailed(true);
      failed(problemText(failure));
    } finally {
      if (mountedRef.current && seq === loadSeqRef.current) {
        setLoading(false);
      }
    }
  }, [topology, startRead, startFreshness, settle, failed]);

  useEffect(() => {
    mountedRef.current = true;
    const seq = ++loadSeqRef.current;
    const signal = startRead();
    startFreshness(seq, signal);
    let freshness: ReadFreshness | undefined;
    topology
      .list(signal, (reported) => {
        freshness = reported;
      })
      .then((next) => {
        if (!mountedRef.current || seq !== loadSeqRef.current) return;
        settle(next, freshness);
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
  }, [topology, startRead, startFreshness, settle, failed]);

  const reads: TopologyReads = useMemo(
    () => Object.assign([...contextReads], snapshot ? { snapshot } : {}),
    [contextReads, snapshot],
  );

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
