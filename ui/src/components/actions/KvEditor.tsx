import { useState } from "react";
import { Plus, X } from "lucide-react";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { apiRequest, type RawTarget } from "@/api/raw";
import { toast } from "@/stores/toast";

interface KvRow {
  key: string;
  value: string;
  removed?: boolean;
}

interface Props {
  context: string;
  target: RawTarget;
  field: "labels" | "annotations";
  initial: Record<string, string>;
  onDone?: () => void;
  onClose?: () => void;
}

/**
 * Key–value map editor for metadata.labels / .annotations.
 * Removed keys are sent with a null value (merge-patch delete semantics).
 */
export function KvEditor({ context, target, field, initial, onDone }: Props) {
  const [rows, setRows] = useState<KvRow[]>(
    Object.entries(initial).map(([key, value]) => ({ key, value })),
  );
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const update = (i: number, patch: Partial<KvRow>) =>
    setRows((rs) => rs.map((r, j) => (j === i ? { ...r, ...patch } : r)));

  const apply = async () => {
    setBusy(true);
    setError(null);
    const map: Record<string, string | null> = {};
    const present = new Set<string>();
    for (const r of rows) {
      if (!r.removed && r.key) {
        map[r.key] = r.value;
        present.add(r.key);
      }
    }
    for (const k of Object.keys(initial)) {
      if (!present.has(k)) map[k] = null;
    }
    const res = await apiRequest(
      "PATCH",
      `/api/clusters/{ctx}/kinds/{kind}/{ns}/{name}/${field}`,
      context,
      target,
      { [field]: map },
    );
    setBusy(false);
    if (res.ok) {
      toast({ title: `Updated ${field}: ${target.name}` });
      onDone?.();
    } else setError(res.error ?? `${res.status}`);
  };

  return (
    <div className="flex flex-col gap-2">
      {rows.map(
        (r, i) =>
          !r.removed && (
            <div key={i} className="flex items-center gap-2">
              <Input
                aria-label={`key ${i}`}
                className="w-56"
                value={r.key}
                onChange={(e) => update(i, { key: e.target.value })}
              />
              <Input
                aria-label={`value ${i}`}
                className="flex-1"
                value={r.value}
                onChange={(e) => update(i, { value: e.target.value })}
              />
              <button
                aria-label={`remove row ${i}`}
                className="rounded-sm p-1 hover:bg-accent"
                onClick={() => update(i, { removed: true })}
              >
                <X className="size-4" />
              </button>
            </div>
          ),
      )}
      <Button
        variant="ghost"
        size="sm"
        className="self-start"
        onClick={() => setRows((rs) => [...rs, { key: "", value: "" }])}
      >
        <Plus className="size-3.5" /> Add entry
      </Button>
      {error && <p className="text-sm text-destructive">{error}</p>}
      <div className="flex justify-end gap-2">
        <Button size="sm" disabled={busy} onClick={apply}>
          {busy ? "Applying…" : "Apply"}
        </Button>
      </div>
    </div>
  );
}
