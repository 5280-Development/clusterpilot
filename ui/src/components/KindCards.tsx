import { Link } from "react-router";
import { CircleDot, TriangleAlert } from "lucide-react";
import { cn } from "@/lib/utils";

export type KindCard = {
  kind?: string;
  total?: number;
  healthy?: number;
  unhealthy?: number;
  eventsByType?: Record<string, number>;
};

/** Per-kind health card grid — shared by HealthPage and the cluster board. */
export function KindCards({ kinds }: { kinds: KindCard[] }) {
  if (kinds.length === 0) return null;
  return (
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
              <span className="text-emerald-400">{k.healthy ?? 0} healthy</span>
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
                      type === "Warning" ? "text-amber-300" : "text-muted-foreground",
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
  );
}
