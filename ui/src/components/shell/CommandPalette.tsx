import { useEffect, useMemo, useRef, useState } from "react";
import { useNavigate } from "react-router";
import { Input } from "@/components/ui/input";
import { useContexts, useKinds, useSearch } from "@/hooks/api";
import { useShell } from "@/stores/shell";
import { useTabs } from "@/stores/tabs";
import { cn } from "@/lib/utils";

const TOOLS: [string, string][] = [
  ["Namespaces", "/namespaces"],
  ["Kubeconfigs", "/kubeconfigs"],
  ["Helm", "/helm"],
  ["Port forwards", "/forwards"],
  ["Metrics", "/metrics"],
  ["Health", "/health"],
  ["Search", "/search"],
];

interface Item {
  key: string;
  label: string;
  group: string;
  run: () => void;
}

/**
 * ⌘K quick-switcher: jump to kinds (opens a tab), tool pages, or switch
 * kubeconfig context. Fuzzy-free — plain substring filter on label.
 */
export function CommandPalette() {
  const navigate = useNavigate();
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState("");
  const [debounced, setDebounced] = useState("");
  const [active, setActive] = useState(0);
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const { context, namespace, setContext } = useShell();
  const openTab = useTabs((s) => s.openTab);
  const { data: kinds } = useKinds(context);
  const { data: contexts } = useContexts();
  const { data: hits } = useSearch(context, debounced);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key === "k") {
        e.preventDefault();
        setActive(0);
        setQuery("");
        setOpen((o) => !o);
      }
    };
    window.addEventListener("keydown", onKey);
    const t = timer.current;
    return () => {
      window.removeEventListener("keydown", onKey);
      if (t) clearTimeout(t);
    };
  }, []);

  const items = useMemo<Item[]>(() => {
    const list: Item[] = [];
    for (const [label, to] of TOOLS)
      list.push({ key: `tool:${to}`, label, group: "Tools", run: () => navigate(to) });
    for (const c of contexts ?? [])
      if (c.name)
        list.push({
          key: `ctx:${c.name}`,
          label: c.name,
          group: "Contexts",
          run: () => setContext(c.name!),
        });
    for (const k of kinds ?? [])
      if (k.kind)
        list.push({
          key: `kind:${k.kind}`,
          label: k.kindName ?? k.kind,
          group: "Kinds",
          run: () => {
            openTab({ kind: k.kind!, namespace: namespace ?? undefined });
            navigate(`/k/${k.kind}${namespace ? `?ns=${namespace}` : ""}`);
          },
        });
    if (query) {
      for (const h of hits ?? [])
        if (h.kind && h.name)
          list.push({
            key: `hit:${h.kind}/${h.namespace}/${h.name}`,
            label: `${h.kindName ?? h.kind}/${h.name}`,
            group: h.namespace ?? "Resources",
            run: () => {
              openTab({ kind: h.kind!, namespace: h.namespace ?? undefined });
              navigate(`/r/${h.kind}/${h.namespace ?? "_all"}/${h.name}`);
            },
          });
    }
    const q = query.toLowerCase();
    return q
      ? list.filter(
          (i) =>
            i.key.startsWith("hit:") || i.label.toLowerCase().includes(q),
        )
      : list;
  }, [kinds, contexts, hits, query, navigate, openTab, namespace, setContext]);

  if (!open) return null;

  const sel = Math.min(active, Math.max(0, items.length - 1));

  const choose = (i: number) => {
    const item = items[i];
    if (!item) return;
    setOpen(false);
    setQuery("");
    item.run();
  };

  return (
    <div
      className="fixed inset-0 z-50 flex items-start justify-center bg-background/60 pt-24"
      onClick={() => setOpen(false)}
    >
      <div
        role="dialog"
        aria-label="command palette"
        className="w-96 rounded-md border bg-card shadow-xl"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="border-b p-2">
          <Input
            autoFocus
            placeholder="Jump to kind, tool, or context…"
            value={query}
            onChange={(e) => {
              const v = e.target.value;
              setQuery(v);
              setActive(0);
              if (timer.current) clearTimeout(timer.current);
              timer.current = setTimeout(() => setDebounced(v), 250);
            }}
            onKeyDown={(e) => {
              if (e.key === "Escape") setOpen(false);
              if (e.key === "ArrowDown") {
                e.preventDefault();
                setActive((a) => Math.min(a + 1, items.length - 1));
              }
              if (e.key === "ArrowUp") {
                e.preventDefault();
                setActive((a) => Math.max(a - 1, 0));
              }
              if (e.key === "Enter") choose(sel);
            }}
          />
        </div>
        <div className="max-h-80 overflow-y-auto p-1" role="listbox">
          {items.length === 0 && (
            <p className="p-2 text-xs text-muted-foreground">No matches.</p>
          )}
          {items.map((item, i) => (
            <button
              key={item.key}
              role="option"
              aria-selected={i === sel}
              className={cn(
                "flex w-full items-center justify-between rounded-sm px-2 py-1.5 text-left text-sm",
                i === sel && "bg-accent",
              )}
              onMouseEnter={() => setActive(i)}
              onClick={() => choose(i)}
            >
              {item.label}
              <span className="text-xs text-muted-foreground">{item.group}</span>
            </button>
          ))}
        </div>
      </div>
    </div>
  );
}
