import { useEffect, useRef } from "react";
import { useNavigate } from "react-router";
import {
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  Pin,
  PinOff,
  X,
} from "lucide-react";
import { cn } from "@/lib/utils";
import { useTabs } from "@/stores/tabs";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";

export function TabBar() {
  const navigate = useNavigate();
  const { tabs, activeId, setActive, closeTab, closeOthers, pinTab } =
    useTabs();

  const tabPath = (kind: string, ns?: string) =>
    `/k/${kind}${ns ? `?ns=${encodeURIComponent(ns)}` : ""}`;

  const activate = (id: string, kind: string, ns?: string) => {
    setActive(id);
    navigate(tabPath(kind, ns));
  };

  const close = (id: string) => {
    const wasActive = activeId === id;
    closeTab(id);
    if (wasActive) {
      const next = useTabs.getState();
      const active = next.tabs.find((t) => t.id === next.activeId);
      navigate(active ? tabPath(active.kind, active.namespace) : "/");
    }
  };

  const stripRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const el = stripRef.current;
    if (!el) return;
    const onWheel = (e: WheelEvent) => {
      if (Math.abs(e.deltaY) > Math.abs(e.deltaX)) {
        e.preventDefault();
        el.scrollLeft += e.deltaY;
      }
    };
    el.addEventListener("wheel", onWheel, { passive: false });
    return () => el.removeEventListener("wheel", onWheel);
  }, [tabs.length]);

  const scrollBy = (dx: number) =>
    stripRef.current?.scrollBy({ left: dx, behavior: "smooth" });

  if (tabs.length === 0) return null;

  return (
    <div className="flex h-8 shrink-0 items-end gap-1 border-b bg-card px-1">
      <div
        ref={stripRef}
        role="tablist"
        aria-label="open resources"
        className="flex min-w-0 flex-1 items-end gap-0.5 overflow-x-auto [scrollbar-width:none] [&::-webkit-scrollbar]:hidden"
      >
        {tabs.map((t) => (
          <div
            key={t.id}
            className={cn(
              "flex h-7 shrink-0 items-center gap-0.5 rounded-t-md border-x border-t px-1.5 text-sm",
              activeId === t.id
                ? "border-border bg-background text-foreground"
                : "border-transparent text-muted-foreground hover:bg-accent/60",
            )}
          >
            <button
              role="tab"
              aria-selected={activeId === t.id}
              aria-label={t.kind}
              className={cn("px-1", !t.pinned && "italic")}
              title={
                t.pinned
                  ? t.kind
                  : `${t.kind} — preview tab; opening another resource replaces it. Pin to keep.`
              }
              onClick={() => activate(t.id, t.kind, t.namespace)}
            >
              {t.kind}
            </button>
            <button
              aria-label={`${t.pinned ? "unpin" : "pin"} ${t.kind}`}
              className="rounded-sm p-0.5 hover:bg-accent"
              onClick={() => pinTab(t.id)}
            >
              {t.pinned ? (
                <PinOff className="size-3" />
              ) : (
                <Pin className="size-3" />
              )}
            </button>
            {!t.pinned && (
              <button
                aria-label={`close ${t.kind}`}
                className="rounded-sm p-0.5 hover:bg-accent"
                onClick={() => close(t.id)}
              >
                <X className="size-3" />
              </button>
            )}
          </div>
        ))}
      </div>
      <button
        aria-label="scroll tabs left"
        className="mb-1 shrink-0 rounded-sm p-1 hover:bg-accent"
        onClick={() => scrollBy(-240)}
      >
        <ChevronLeft className="size-3.5 text-muted-foreground" />
      </button>
      <button
        aria-label="scroll tabs right"
        className="mb-1 shrink-0 rounded-sm p-1 hover:bg-accent"
        onClick={() => scrollBy(240)}
      >
        <ChevronRight className="size-3.5 text-muted-foreground" />
      </button>
      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <button
            aria-label="tab list"
            className="mb-1 shrink-0 rounded-sm p-1 hover:bg-accent"
          >
            <ChevronDown className="size-3.5 text-muted-foreground" />
          </button>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end">
          {tabs.map((t) => (
            <DropdownMenuItem
              key={t.id}
              onSelect={() => activate(t.id, t.kind, t.namespace)}
            >
              <span className={cn(t.id === activeId && "font-semibold")}>
                {t.kind}
                {t.namespace ? ` · ${t.namespace}` : ""}
              </span>
            </DropdownMenuItem>
          ))}
          <DropdownMenuSeparator />
          <DropdownMenuItem
            disabled={!activeId}
            onSelect={() => activeId && closeOthers(activeId)}
          >
            Close others
          </DropdownMenuItem>
          <DropdownMenuItem
            onSelect={() => {
              for (const t of useTabs.getState().tabs.filter((x) => !x.pinned))
                closeTab(t.id);
              navigate("/");
            }}
          >
            Close all unpinned
          </DropdownMenuItem>
        </DropdownMenuContent>
      </DropdownMenu>
    </div>
  );
}
