import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@/components/ui/table";
import { Button } from "@/components/ui/button";
import { apiRequest, expandPath, type RawTarget } from "@/api/raw";
import type { VerbDef } from "@/lib/verbs";
import type { components } from "@/api/schema";

type RolloutStatus = components["schemas"]["RolloutStatus"];
type RolloutRevision = components["schemas"]["RolloutRevision"];

interface Props {
  context: string;
  target: RawTarget;
  verb: VerbDef;
  onClose?: () => void;
}

export function RolloutDialog({ context, target, verb, onClose }: Props) {
  const [undoErr, setUndoErr] = useState<string | null>(null);
  const isStatus = verb.viewer === "rollout-status";

  const { data } = useQuery({
    queryKey: ["rollout", context, target.kind, target.namespace, target.name, verb.viewer],
    queryFn: async () => {
      const url = expandPath(verb.path, context, target);
      const res = await fetch(`${globalThis.location?.origin ?? ""}${url}`, {
        credentials: "same-origin",
      });
      if (!res.ok) throw new Error(`${res.status}`);
      return (await res.json()) as RolloutStatus | RolloutRevision[];
    },
  });

  const undo = async (revision: number) => {
    setUndoErr(null);
    const res = await apiRequest(
      "POST",
      "/api/clusters/{ctx}/rollout/{kind}/{ns}/{name}/undo",
      context,
      target,
      { toRevision: revision },
    );
    if (!res.ok) setUndoErr(res.error ?? `${res.status}`);
  };

  return (
    <Dialog open onOpenChange={(o) => !o && onClose?.()}>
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

        {isStatus && data && !Array.isArray(data) && (
          <div className="text-sm">
            <p>
              Replicas: {(data as RolloutStatus).updatedReplicas ?? 0}/
              {(data as RolloutStatus).desired ?? "?"}
              {(data as RolloutStatus).complete && " — complete"}
            </p>
            {(data as RolloutStatus).conditions?.map((c) => (
              <p key={c.type} className="text-muted-foreground">
                {c.type}: {c.status} {c.reason && `(${c.reason})`}
              </p>
            ))}
          </div>
        )}

        {!isStatus && Array.isArray(data) && (
          <Table>
            <TableHeader>
              <TableRow>
                <TableHead>Revision</TableHead>
                <TableHead>Name</TableHead>
                <TableHead>Change</TableHead>
                <TableHead />
              </TableRow>
            </TableHeader>
            <TableBody>
              {data.map((r) => (
                <TableRow key={r.revision}>
                  <TableCell>{r.revision}</TableCell>
                  <TableCell className="max-w-48 truncate">{r.name}</TableCell>
                  <TableCell className="max-w-48 truncate">
                    {r.changeCause ?? "—"}
                  </TableCell>
                  <TableCell>
                    <Button
                      variant="ghost"
                      size="sm"
                      aria-label={`undo to revision ${r.revision}`}
                      onClick={() => r.revision !== undefined && undo(r.revision)}
                    >
                      Undo
                    </Button>
                  </TableCell>
                </TableRow>
              ))}
            </TableBody>
          </Table>
        )}
        {undoErr && <p className="text-sm text-destructive">{undoErr}</p>}
      </DialogContent>
    </Dialog>
  );
}
