import { useState } from "react";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { apiRequest, type RawTarget } from "@/api/raw";
import { toast } from "@/stores/toast";
import type { VerbDef } from "@/lib/verbs";

interface Props {
  context: string;
  target: RawTarget;
  verb: VerbDef;
  open?: boolean;
  onClose?: () => void;
  onDone?: () => void;
  /** response data on success — e.g. debug returns the container name */
  onSuccess?: (data: unknown) => void;
}

export function ActionDialog({ context, target, verb, open = true, onClose, onDone, onSuccess }: Props) {
  const [values, setValues] = useState<Record<string, string | boolean>>({});
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const fields = verb.fields ?? [];

  const invalid = fields.some(
    (f) =>
      f.required &&
      (values[f.key] === undefined ||
        values[f.key] === "" ||
        values[f.key] === false),
  );

  const submit = async () => {
    if (invalid) return;
    setBusy(true);
    setError(null);
    const body: Record<string, unknown> = {};
    for (const f of fields) {
      const v = values[f.key];
      if (v === undefined || v === "") continue;
      body[f.key] =
        f.type === "number" ? Number(v) : f.type === "checkbox" ? v === true : v;
    }
    const res = await apiRequest(
      verb.method,
      verb.path,
      context,
      target,
      fields.length ? body : undefined,
    );
    setBusy(false);
    if (res.ok) {
      toast({ title: `${verb.label}: ${target.name}` });
      onSuccess?.(res.data);
      onDone?.();
      onClose?.();
    } else {
      setError(res.error ?? `${res.status}`);
    }
  };

  return (
    <Dialog open={open} onOpenChange={(o) => !o && onClose?.()}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>
            {verb.label} — {target.name}
          </DialogTitle>
          <DialogDescription>
            {target.kind}
            {target.namespace ? ` in ${target.namespace}` : ""}
          </DialogDescription>
        </DialogHeader>
        <div className="flex flex-col gap-3">
          {fields.map((f) => (
            <label key={f.key} className="flex flex-col gap-1 text-sm">
              <span>
                {f.label}
                {f.required && <span className="text-destructive"> *</span>}
              </span>
              {f.type === "checkbox" ? (
                <input
                  type="checkbox"
                  role="checkbox"
                  aria-label={f.label}
                  className="size-4"
                  checked={values[f.key] === true}
                  onChange={(e) =>
                    setValues((v) => ({ ...v, [f.key]: e.target.checked }))
                  }
                />
              ) : f.type === "select" ? (
                <select
                  aria-label={f.label}
                  className="h-8 rounded-md border border-input bg-transparent px-2 text-sm"
                  value={(values[f.key] as string) ?? ""}
                  onChange={(e) =>
                    setValues((v) => ({ ...v, [f.key]: e.target.value }))
                  }
                >
                  <option value="">—</option>
                  {f.options?.map((o) => (
                    <option key={o} value={o}>
                      {o}
                    </option>
                  ))}
                </select>
              ) : (
                <Input
                  type={f.type === "number" ? "number" : "text"}
                  aria-label={f.label}
                  value={(values[f.key] as string) ?? ""}
                  onChange={(e) =>
                    setValues((v) => ({ ...v, [f.key]: e.target.value }))
                  }
                />
              )}
            </label>
          ))}
          {error && <p className="text-sm text-destructive">{error}</p>}
        </div>
        <DialogFooter>
          <Button variant="outline" size="sm" onClick={onClose}>
            Cancel
          </Button>
          <Button
            size="sm"
            variant={verb.danger ? "destructive" : "default"}
            disabled={busy || invalid}
            onClick={submit}
          >
            {busy ? "Applying…" : "Apply"}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
