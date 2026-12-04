import { useCallback, useMemo, useState } from "react";
import { useNavigate } from "react-router";
import {
  ChevronDown,
  ChevronRight,
  ChevronsDownUp,
  Star,
} from "lucide-react";
import { TreeIcon } from "@/components/icons";
import { Input } from "@/components/ui/input";
import { cn } from "@/lib/utils";
import { KIND_GROUPS, groupFor, type KindGroup } from "@/lib/kind-groups";
import { useKinds } from "@/hooks/api";
import { useShell } from "@/stores/shell";
import { useTabs } from "@/stores/tabs";
import { SIDEBAR_MAX_WIDTH, SIDEBAR_MIN_WIDTH, usePrefs } from "@/stores/prefs";

/** Collapsible branch header shared by Favorites, kind groups, and Tools. */
function SectionHeader({
  label,
  collapsed,
  onToggle,
}: {
  label: string;
  collapsed: boolean;
  onToggle: () => void;
}) {
  return (
    <button
      className="flex w-full items-center gap-1 px-2 py-1 text-xs font-semibold uppercase tracking-wide text-muted-foreground hover:text-foreground"
      aria-label={label.toLowerCase()}
      onClick={onToggle}
    >
      {collapsed ? (
        <ChevronRight className="size-3" />
      ) : (
        <ChevronDown className="size-3" />
      )}
      {label}
    </button>
  );
}

function KindRow({
  kind,
  label,
  onOpen,
}: {
  kind: string;
  label: string;
  onOpen: (kind: string) => void;
}) {
  const { favorites, toggleFavorite } = usePrefs();
  const fav = favorites.includes(kind);

  return (
    <div className="group flex items-center gap-1 rounded-sm px-2 py-0.5 text-sm hover:bg-accent">
      <button
        className="flex-1 truncate text-left"
        onClick={() => onOpen(kind)}
      >
        {label}
      </button>
      <button
        aria-label={`favorite ${kind}`}
        className={cn(
          "opacity-0 transition-opacity group-hover:opacity-100",
          fav && "opacity-100",
        )}
        onClick={() => toggleFavorite(kind)}
      >
        <Star
          className={cn(
            "size-3.5",
            fav ? "fill-amber-400 text-amber-400" : "text-muted-foreground",
          )}
        />
      </button>
    </div>
  );
}

export function Sidebar() {
  const navigate = useNavigate();
  const { context, namespace, globalFilter } = useShell();
  const openTab = useTabs((s) => s.openTab);
  const {
    favorites,
    collapsed,
    toggleCollapsed,
    pushRecent,
    sidebarWidth,
    sidebarCollapsed,
    setSidebarWidth,
    toggleSidebar,
  } = usePrefs();
  const { data: kinds } = useKinds(context);
  const [typeahead, setTypeahead] = useState("");

  const startResize = useCallback(
    (e: React.MouseEvent) => {
      e.preventDefault();
      const startX = e.clientX;
      const startWidth = usePrefs.getState().sidebarWidth;
      const onMove = (ev: MouseEvent) =>
        setSidebarWidth(startWidth + ev.clientX - startX);
      const onUp = () => {
        window.removeEventListener("mousemove", onMove);
        window.removeEventListener("mouseup", onUp);
      };
      window.addEventListener("mousemove", onMove);
      window.addEventListener("mouseup", onUp);
    },
    [setSidebarWidth],
  );

  const open = (kind: string) => {
    if (kind === "namespaces") {
      navigate("/namespaces");
      return;
    }
    openTab({ kind, namespace: namespace ?? undefined });
    pushRecent(kind);
    navigate(`/k/${kind}${namespace ? `?ns=${namespace}` : ""}`);
  };

  const collapseAll = () => {
    usePrefs.setState((s) => ({
      collapsed: [
        ...new Set([...s.collapsed, "Favorites", ...KIND_GROUPS, "Tools"]),
      ],
    }));
  };

  const filter = typeahead || globalFilter;
  const filtered = useMemo(() => {
    const list = kinds ?? [];
    if (!filter) return list;
    const q = filter.toLowerCase();
    return list.filter(
      (k) =>
        k.kind?.toLowerCase().includes(q) ||
        k.kindName?.toLowerCase().includes(q),
    );
  }, [kinds, filter]);

  const grouped = useMemo(() => {
    const map = new Map<KindGroup, typeof filtered>();
    for (const g of KIND_GROUPS) map.set(g, []);
    for (const k of filtered) {
      map.get(groupFor(k.kind ?? ""))?.push(k);
    }
    return map;
  }, [filtered]);

  const favoriteKinds = filtered.filter((k) =>
    favorites.includes(k.kind ?? ""),
  );

  if (sidebarCollapsed) {
    return (
      <nav
        className="flex w-10 shrink-0 flex-col items-center border-r bg-card pt-2"
        aria-label="kinds collapsed"
      >
        <button
          aria-label="expand sidebar"
          className="rounded-sm p-1 hover:bg-accent"
          onClick={toggleSidebar}
        >
          <TreeIcon className="size-4 text-muted-foreground" />
        </button>
      </nav>
    );
  }

  return (
    <nav
      className="relative flex shrink-0 flex-col border-r bg-card"
      aria-label="kinds"
      style={{ width: sidebarWidth }}
    >
      <div className="flex items-center gap-1 p-2">
        <Input
          placeholder="Filter kinds…"
          value={typeahead}
          aria-label="filter kinds"
          onChange={(e) => setTypeahead(e.target.value)}
        />
        <button
          aria-label="collapse all"
          title="Collapse all branches and leaves"
          className="rounded-sm p-1 hover:bg-accent"
          onClick={collapseAll}
        >
          <ChevronsDownUp className="size-4 text-muted-foreground" />
        </button>
        <button
          aria-label="collapse sidebar"
          className="rounded-sm p-1 hover:bg-accent"
          onClick={toggleSidebar}
        >
          <TreeIcon className="size-4 text-muted-foreground" />
        </button>
      </div>
      <div className="flex-1 overflow-y-auto px-1 pb-2">
        {favoriteKinds.length > 0 && (
          <section>
            <SectionHeader
              label="Favorites"
              collapsed={collapsed.includes("Favorites")}
              onToggle={() => toggleCollapsed("Favorites")}
            />
            {!collapsed.includes("Favorites") && (
              <div className="ml-3.5 border-l border-border/60 pl-1">
                {favoriteKinds.map((k) => (
                  <KindRow
                    key={k.kind}
                    kind={k.kind ?? ""}
                    label={k.kindName ?? k.kind ?? ""}
                    onOpen={open}
                  />
                ))}
              </div>
            )}
          </section>
        )}
        {KIND_GROUPS.map((group) => {
          const items = grouped.get(group) ?? [];
          if (items.length === 0) return null;
          const isCollapsed = collapsed.includes(group);
          return (
            <section key={group}>
              <SectionHeader
                label={group}
                collapsed={isCollapsed}
                onToggle={() => toggleCollapsed(group)}
              />
              {!isCollapsed && (
                <div className="ml-3.5 border-l border-border/60 pl-1">
                  {items.map((k) => (
                    <KindRow
                      key={k.kind}
                      kind={k.kind ?? ""}
                      label={k.kindName ?? k.kind ?? ""}
                      onOpen={open}
                    />
                  ))}
                </div>
              )}
            </section>
          );
        })}
        <section>
          <SectionHeader
            label="Tools"
            collapsed={collapsed.includes("Tools")}
            onToggle={() => toggleCollapsed("Tools")}
          />
          {!collapsed.includes("Tools") && (
            <div className="ml-3.5 border-l border-border/60 pl-1">
              {(
                [
                  ["Kubeconfigs", "/kubeconfigs"],
                  ["Helm", "/helm"],
                  ["Port forwards", "/forwards"],
                  ["Metrics", "/metrics"],
                  ["Health", "/health"],
                  ["Board", "/board"],
                ] as [string, string][]
              ).map(([label, to]) => (
                <button
                  key={to}
                  className="relative flex w-full rounded-sm py-0.5 pl-3 pr-1 text-left text-sm before:absolute before:left-0 before:top-1/2 before:h-px before:w-2 before:bg-border/60 hover:bg-accent"
                  onClick={() => navigate(to)}
                >
                  {label}
                </button>
              ))}
            </div>
          )}
        </section>
      </div>
      <div
        role="separator"
        aria-label="resize sidebar"
        aria-orientation="vertical"
        aria-valuenow={sidebarWidth}
        aria-valuemin={SIDEBAR_MIN_WIDTH}
        aria-valuemax={SIDEBAR_MAX_WIDTH}
        tabIndex={0}
        className="absolute inset-y-0 right-0 w-1 cursor-col-resize hover:bg-accent focus-visible:bg-accent focus-visible:outline-none"
        onMouseDown={startResize}
        onKeyDown={(e) => {
          if (e.key === "ArrowLeft") setSidebarWidth(sidebarWidth - 16);
          if (e.key === "ArrowRight") setSidebarWidth(sidebarWidth + 16);
        }}
      />
    </nav>
  );
}
