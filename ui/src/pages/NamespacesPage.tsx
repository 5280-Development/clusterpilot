import { useMemo } from "react";
import { useNavigate } from "react-router";
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@/components/ui/table";
import { useNamespaces } from "@/hooks/api";
import { useNamespaceOverview } from "@/hooks/tools";
import { useShell } from "@/stores/shell";
import { cn } from "@/lib/utils";

/**
 * Per-namespace aggregate view: status, workload health counters, service
 * inventory, quota usage, PVC status. Clicking a row scopes the app to
 * that namespace and opens its pods.
 */
export function NamespacesPage() {
  const navigate = useNavigate();
  const { context, setNamespace } = useShell();
  const { data: nsTable } = useNamespaces(context);

  const names = useMemo(
    () =>
      (nsTable?.rows ?? [])
        .map((r) => r.name)
        .filter((n): n is string => !!n)
        .sort(),
    [nsTable],
  );
  const { data: overviews } = useNamespaceOverview(context, names);

  const pick = (ns: string) => {
    setNamespace(ns);
    navigate(`/k/pods?ns=${ns}`);
  };

  return (
    <div className="h-full overflow-auto p-4 text-sm">
      <h2 className="mb-3 font-medium">
        Namespaces
        <span className="ml-2 text-xs font-normal text-muted-foreground">
          {names.length}
        </span>
      </h2>
      <Table>
        <TableHeader>
          <TableRow>
            <TableHead>Name</TableHead>
            <TableHead>Status</TableHead>
            <TableHead>Failing pods</TableHead>
            <TableHead>Warnings</TableHead>
            <TableHead>Restarts</TableHead>
            <TableHead>Services</TableHead>
            <TableHead>Ingresses</TableHead>
            <TableHead>PVCs</TableHead>
            <TableHead>Quotas</TableHead>
          </TableRow>
        </TableHeader>
        <TableBody>
          {(overviews ?? []).map((o) => {
            const health = o.health;
            const pvc = o.pvcCounts;
            const bad = (health?.failingPods ?? 0) > 0;
            return (
              <TableRow
                key={o.name}
                className="cursor-pointer"
                onClick={() => o.name && pick(o.name)}
              >
                <TableCell className="font-medium">{o.name}</TableCell>
                <TableCell>
                  <span
                    className={cn(
                      o.status === "Active"
                        ? "text-emerald-400"
                        : "text-amber-300",
                    )}
                  >
                    {o.status ?? "—"}
                  </span>
                </TableCell>
                <TableCell className={cn(bad && "font-medium text-red-400")}>
                  {health?.failingPods ?? 0}
                </TableCell>
                <TableCell
                  className={cn(
                    (health?.warningEvents ?? 0) > 0 && "text-amber-300",
                  )}
                >
                  {health?.warningEvents ?? 0}
                </TableCell>
                <TableCell
                  className={cn(
                    (health?.recentRestarts ?? 0) > 0 && "text-amber-300",
                  )}
                >
                  {health?.recentRestarts ?? 0}
                </TableCell>
                <TableCell>{o.counts?.services ?? 0}</TableCell>
                <TableCell>{o.counts?.ingresses ?? 0}</TableCell>
                <TableCell>
                  {pvc ? `${pvc.bound ?? 0}/${pvc.total ?? 0}` : "—"}
                </TableCell>
                <TableCell>{o.quotas?.length ?? 0}</TableCell>
              </TableRow>
            );
          })}
        </TableBody>
      </Table>
      {names.length > 0 && (overviews?.length ?? 0) === 0 && (
        <p className="mt-2 text-xs text-muted-foreground">
          Loading namespace overviews…
        </p>
      )}
    </div>
  );
}
