import { useEffect } from "react";
import { useQueryClient } from "@tanstack/react-query";
import {
  CHANNEL_CONNECTION_STATUS,
  CHANNEL_RESOURCES,
  type Frame,
} from "./client";
import { useSocket } from "./context";
import { applyWatchDelta, type WatchDelta } from "@/lib/watch-delta";
import type { components } from "@/api/schema";

type Row = components["schemas"]["Row"];
type ClusterConnection = components["schemas"]["ClusterConnection"];

/** Server `StatusPayload`: cluster lifecycle transition for frame.context. */
interface StatusPayload {
  status?: string;
  detail?: string;
  occurredAt?: string;
}

/**
 * Bridges the `connection-status` channel into the `["clusters"]` cache:
 * a wildcard subscription (no context) receives every cluster's
 * transitions, so status dots update live without polling `/api/clusters`.
 */
export function useConnectionStatusBridge() {
  const socket = useSocket();
  const qc = useQueryClient();

  useEffect(() => {
    if (!socket) return;
    const sub = socket.subscribe({ channel: CHANNEL_CONNECTION_STATUS });
    const off = socket.onFrame(CHANNEL_CONNECTION_STATUS, (frame: Frame) => {
      if (frame.type !== "connection-status" || !frame.context) return;
      const status = (frame.payload as StatusPayload | undefined)
        ?.status as ClusterConnection["status"];
      if (!status) return;
      const ctx = frame.context;
      qc.setQueryData<ClusterConnection[]>(["clusters"], (old) =>
        old?.map((c) => (c.context === ctx ? { ...c, status } : c)),
      );
    });
    return () => {
      off();
      socket.unsubscribe(sub);
    };
  }, [socket, qc]);
}

/** Server `DeltaPayload`: action add|update|delete, name, uid, resource, row. */
interface DeltaPayload {
  action: "add" | "update" | "delete";
  row?: Row;
}

const ACTION_MAP: Record<string, WatchDelta["type"]> = {
  add: "ADDED",
  update: "MODIFIED",
  delete: "DELETED",
};

/**
 * Bridges the `resources` channel into the TanStack cache: a
 * `resource-delta` frame patches cached kind tables in place, so lists
 * update live without refetching.
 */
export function useWatchBridge(
  context: string | null,
  kind: string | undefined,
  namespace?: string,
) {
  const socket = useSocket();
  const qc = useQueryClient();

  useEffect(() => {
    if (!socket || !context || !kind) return;
    const sub = socket.subscribe({
      channel: CHANNEL_RESOURCES,
      context,
      kind,
      namespace,
    });
    const off = socket.onFrame(CHANNEL_RESOURCES, (frame: Frame) => {
      if (frame.type !== "resource-delta") return;
      if (frame.context !== context || frame.kind !== kind) return;
      const p = frame.payload as DeltaPayload | undefined;
      const type = p && ACTION_MAP[p.action];
      if (!type) return;
      applyWatchDelta(qc, { type, context, kind, row: p?.row });
    });
    return () => {
      off();
      socket.unsubscribe(sub);
    };
  }, [socket, context, kind, namespace, qc]);
}
