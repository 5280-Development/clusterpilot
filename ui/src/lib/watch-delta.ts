import { QueryClient } from "@tanstack/react-query";
import type { components } from "@/api/schema";

type Row = components["schemas"]["Row"];
type TableModel = components["schemas"]["TableModel"];

export interface WatchDelta {
  type: "ADDED" | "MODIFIED" | "DELETED" | "BOOKMARK" | "ERROR";
  context: string;
  kind: string;
  row?: Row;
}

export function tableKey(context: string, kind: string, namespace?: string) {
  return ["table", context, kind, namespace] as const;
}

/**
 * Patch a watch delta into every cached table for that kind — any namespace
 * scope whose list could contain the row (all-ns lists always; scoped lists
 * only when the row's namespace matches).
 */
export function applyWatchDelta(qc: QueryClient, delta: WatchDelta) {
  if (!delta.row && delta.type !== "ERROR") return;
  const { kind, context } = delta;

  qc.setQueriesData<TableModel>(
    {
      predicate: (q) =>
        q.queryKey[0] === "table" &&
        q.queryKey[1] === context &&
        q.queryKey[2] === kind,
    },
    (old) => {
      if (!old?.rows || !delta.row) return old;
      const uid = delta.row.uid;
      const rows = old.rows;

      switch (delta.type) {
        case "ADDED": {
          if (uid && rows.some((r) => r.uid === uid)) return old;
          return { ...old, rows: [...rows, delta.row] };
        }
        case "MODIFIED": {
          return {
            ...old,
            rows: rows.map((r) =>
              uid && r.uid === uid ? delta.row! : r,
            ),
          };
        }
        case "DELETED": {
          return {
            ...old,
            rows: rows.filter((r) => !(uid && r.uid === uid)),
          };
        }
        default:
          return old;
      }
    },
  );
}
