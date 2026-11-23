import { useNavigate } from "react-router";
import { ChevronDown, Search } from "lucide-react";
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

  // Join kubeconfig contexts with live connection state by name.
  const connByCtx = new Map(
    (clusters ?? []).map((c) => [c.context, c] as const),
  );

  const pick = (ctx: string) => {
    setContext(ctx);
    connect.mutate(ctx);
  };

  return (
    <header className="flex h-10 shrink-0 items-center gap-2 border-b bg-card px-3">
      <span className="mr-2 text-sm font-semibold tracking-tight">KubeView</span>

      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <Button variant="outline" size="sm" className="gap-1.5">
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

      <div className="ml-auto flex w-64 items-center">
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
    </header>
  );
}
