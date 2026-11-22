import { useNavigate } from "react-router";
import { Pin, PinOff, X } from "lucide-react";
import { cn } from "@/lib/utils";
import { useTabs } from "@/stores/tabs";

export function TabBar() {
  const navigate = useNavigate();
  const { tabs, activeId, setActive, closeTab, pinTab } = useTabs();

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

  if (tabs.length === 0) return null;

  return (
    <div
      className="flex h-8 shrink-0 items-end gap-0.5 overflow-x-auto border-b bg-card px-1"
      role="tablist"
      aria-label="open resources"
    >
      {tabs.map((t) => (
        <div
          key={t.id}
          className={cn(
            "flex h-7 items-center gap-0.5 rounded-t-md border-x border-t px-1.5 text-sm",
            activeId === t.id
              ? "border-border bg-background text-foreground"
              : "border-transparent text-muted-foreground hover:bg-accent/60",
          )}
        >
          <button
            role="tab"
            aria-selected={activeId === t.id}
            aria-label={t.kind}
            className="px-1"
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
  );
}
