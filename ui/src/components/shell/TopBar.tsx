import { useEffect, useMemo, useRef } from "react";
import { useNavigate } from "react-router";
import { ChevronDown, HeartPulse, Search } from "lucide-react";
import { AppIcon } from "@/components/icons";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { useShell } from "@/stores/shell";
import {
  useClusters,
  useConnect,
  useContexts,
  useNamespaces,
} from "@/hooks/api";
import { useHealth } from "@/hooks/tools";
import { useConnectionStatusBridge } from "@/ws/bridge";
import { cn } from "@/lib/utils";

function statusDot(status?: string) {
  switch (status) {
    case "CONNECTED":
      return "bg-emerald-500";
    case "RECONNECTING":
      return "bg-amber-500";
    default:
      return "bg-muted-foreground/50";
  }
}

export function TopBar() {
  const navigate = useNavigate();
  const { context, namespace, globalFilter, setContext, setNamespace, setGlobalFilter } =
    useShell();
  const { data: contexts } = useContexts();
  const { data: clusters } = useClusters();
  const connect = useConnect();
  const { data: namespaces } = useNamespaces(context);
  const { data: health } = useHealth(context);
  useConnectionStatusBridge();

  // Join kubeconfig contexts with live connection state by name.
  const connByCtx = useMemo(
    () => new Map((clusters ?? []).map((c) => [c.context, c] as const)),
    [clusters],
  );
  const activeStatus = context ? connByCtx.get(context)?.status : undefined;

  // A persisted context survives reload, but the server-side connection does
  // not — reconnect once the cluster list resolves and it isn't already up.
  const attempted = useRef<string | null>(null);
  useEffect(() => {
    if (!context || !clusters || connect.isPending) return;
    if (connByCtx.get(context)?.status === "CONNECTED") return;
    if (attempted.current === context) return;
    attempted.current = context;
    connect.mutate(context);
  }, [context, clusters, connByCtx, connect]);

  const findings = (health?.sections ?? []).flatMap((s) => s.items ?? []);
  const critical = findings.filter(
    (f) => f.severity === "critical",
  ).length;
  const warnings = findings.length - critical;

  const pick = (ctx: string) => {
    setContext(ctx);
    connect.mutate(ctx);
  };

  return (
    <header className="flex h-10 shrink-0 items-center gap-2 border-b bg-card px-3">
      <AppIcon className="size-5 text-emerald-400" />
      <span className="mr-2 text-sm font-semibold tracking-tight">
        ClusterPilot
      </span>

      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <Button variant="outline" size="sm" className="gap-1.5">
            {context && (
              <span
                className={`size-2 rounded-full ${statusDot(activeStatus)}`}
                aria-label={`connection ${activeStatus ?? "unknown"}`}
              />
            )}
            {context ?? "Select context"}
            <ChevronDown className="size-3.5 opacity-60" />
          </Button>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="start">
          <DropdownMenuLabel>Contexts</DropdownMenuLabel>
          {contexts?.map((ci) => {
            const conn = connByCtx.get(ci.name ?? "");
            return (
              <DropdownMenuItem
                key={ci.name}
                onSelect={() => ci.name && pick(ci.name)}
              >
                <span
                  className={`size-2 rounded-full ${statusDot(conn?.status)}`}
                  aria-hidden
                />
                {ci.name}
                {ci.currentContext && (
                  <span className="text-xs text-muted-foreground">current</span>
                )}
                {conn?.protection === "READ_ONLY" && (
                  <span className="ml-auto text-xs text-muted-foreground">
                    read-only
                  </span>
                )}
              </DropdownMenuItem>
            );
          })}
        </DropdownMenuContent>
      </DropdownMenu>

      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <Button
            variant="outline"
            size="sm"
            className="gap-1.5"
            disabled={!context}
          >
            {namespace ?? "All namespaces"}
            <ChevronDown className="size-3.5 opacity-60" />
          </Button>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="start">
          <DropdownMenuItem onSelect={() => setNamespace(null)}>
            All namespaces
          </DropdownMenuItem>
          <DropdownMenuSeparator />
          {namespaces?.rows?.map((ns) => (
            <DropdownMenuItem
              key={ns.name}
              onSelect={() => ns.name && setNamespace(ns.name)}
            >
              {ns.name}
            </DropdownMenuItem>
          ))}
        </DropdownMenuContent>
      </DropdownMenu>

      <div className="ml-auto flex items-center gap-2">
        <button
          aria-label="cluster health"
          title={
            findings.length
              ? `${critical} critical, ${warnings} warning`
              : "Cluster healthy"
          }
          className="relative rounded-sm p-1.5 hover:bg-accent"
          onClick={() => navigate("/health")}
        >
          <HeartPulse
            className={cn(
              "size-4",
              critical > 0
                ? "text-red-400"
                : warnings > 0
                  ? "text-amber-300"
                  : "text-emerald-500",
            )}
          />
          {findings.length > 0 && (
            <span className="absolute -right-0.5 -top-0.5 rounded-full bg-red-500 px-1 text-[10px] font-medium leading-3 text-white">
              {findings.length}
            </span>
          )}
        </button>
        <div className="flex w-64 items-center">
        <Search className="pointer-events-none -mr-6 size-3.5 text-muted-foreground" />
        <Input
          className="pl-7"
          placeholder="Search…"
          value={globalFilter}
          aria-label="global filter"
          onChange={(e) => setGlobalFilter(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === "Enter" && globalFilter) {
              navigate(`/search?q=${encodeURIComponent(globalFilter)}`);
            }
          }}
        />
        </div>
      </div>
    </header>
  );
}
