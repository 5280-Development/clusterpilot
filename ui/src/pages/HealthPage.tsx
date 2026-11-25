import { Link } from "react-router";
import { CircleDot, TriangleAlert } from "lucide-react";
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@/components/ui/table";
import { useHealth } from "@/hooks/tools";
import { useShell } from "@/stores/shell";
import { cn } from "@/lib/utils";

const SEVERITY_CLASS: Record<string, string> = {
  critical: "text-red-400",
  warning: "text-amber-300",
};

/** Health findings for the cluster, scoped to the active namespace. */
export function HealthPage() {
  const { context, namespace } = useShell();
  const { data: health } = useHealth(context, namespace ?? undefined);

  const sections = health?.sections ?? [];
  const kinds = health?.kinds ?? [];
  const total = sections.reduce((n, s) => n + (s.items?.length ?? 0), 0);

  return (
    <div className="h-full overflow-auto p-4 text-sm">
      <h2 className="font-medium">
        Cluster health
        {namespace ? ` — ${namespace}` : ""}
        <span className="ml-2 text-xs font-normal text-muted-foreground">
          {total} finding{total === 1 ? "" : "s"}
        </span>
      </h2>
      {kinds.length > 0 && (
        <div className="mt-3 grid gap-2 sm:grid-cols-2 lg:grid-cols-3">
          {kinds.map((k) => {
            const kind = k.kind ?? "";
            const events = Object.entries(k.eventsByType ?? {}).filter(
              ([, n]) => n > 0,
            );
            return (
              <Link
                key={kind}
                to={`/k/${kind}`}
                className="rounded-md border border-border p-3 transition-colors hover:border-sky-500/50"
              >
                <div className="flex items-center justify-between">
                  <span className="text-sm font-medium">{kind}</span>
                  <span className="text-xs text-muted-foreground">
                    {k.total ?? 0}
                  </span>
                </div>
                <div className="mt-1.5 flex gap-3 text-xs">
                  <span className="text-emerald-400">
                    {k.healthy ?? 0} healthy
                  </span>
                  <span
                    className={cn(
                      (k.unhealthy ?? 0) > 0
                        ? "text-red-400"
                        : "text-muted-foreground",
                    )}
                  >
                    {k.unhealthy ?? 0} unhealthy
                  </span>
                </div>
                {events.length > 0 && (
                  <div className="mt-1.5 flex gap-3 text-xs">
                    {events.map(([type, n]) => (
                      <span
                        key={type}
                        className={cn(
                          "inline-flex items-center gap-1",
                          type === "Warning"
                            ? "text-amber-300"
                            : "text-muted-foreground",
                        )}
                      >
                        {type === "Warning" ? (
                          <TriangleAlert className="h-3 w-3" />
                        ) : (
                          <CircleDot className="h-3 w-3" />
                        )}
                        {n} {type}
                      </span>
                    ))}
                  </div>
                )}
              </Link>
            );
          })}
        </div>
      )}
      {sections.length === 0 && (
        <p className="mt-2 text-xs text-muted-foreground">
          No findings — everything healthy.
        </p>
      )}
      {sections.map((sec) => (
        <section key={sec.category} className="mt-4">
          <h3 className="mb-1 text-xs font-semibold uppercase tracking-wide text-muted-foreground">
            {sec.category}
          </h3>
          <Table>
            <TableHeader>
              <TableRow>
                <TableHead className="w-20">Severity</TableHead>
                <TableHead>Resource</TableHead>
                <TableHead>Reason</TableHead>
                <TableHead>Message</TableHead>
              </TableRow>
            </TableHeader>
            <TableBody>
              {(sec.items ?? []).map((it, i) => (
                <TableRow key={`${it.kind}/${it.namespace}/${it.name}/${i}`}>
                  <TableCell
                    className={cn(
                      "font-medium uppercase text-xs",
                      SEVERITY_CLASS[it.severity?.toLowerCase() ?? "info"],
                    )}
                  >
                    {it.severity ?? "?"}
                  </TableCell>
                  <TableCell>
                    {it.kind && it.name ? (
                      <Link
                        to={`/r/${it.kind}/${it.namespace ?? "_all"}/${it.name}`}
                        className="text-sky-400 hover:underline"
                      >
                        {it.kind}/{it.name}
                      </Link>
                    ) : (
                      (it.name ?? "—")
                    )}
                  </TableCell>
                  <TableCell>{it.reason ?? "—"}</TableCell>
                  <TableCell className="max-w-96 truncate">
                    {it.message ?? "—"}
                  </TableCell>
                </TableRow>
              ))}
            </TableBody>
          </Table>
        </section>
      ))}
    </div>
  );
}
