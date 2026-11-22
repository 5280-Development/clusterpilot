import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { KvEditor } from "./KvEditor";
import type { VerbDef } from "@/lib/verbs";
import type { RawTarget } from "@/api/raw";

interface Props {
  context: string;
  target: RawTarget;
  verb: VerbDef;
  initial: Record<string, string>;
  onDone?: () => void;
  onClose?: () => void;
}

export function KvDialog({ context, target, verb, initial, onDone, onClose }: Props) {
  const field = verb.id === "edit-annotations" ? "annotations" : "labels";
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
        <KvEditor
          context={context}
          target={target}
          field={field}
          initial={initial}
          onDone={() => {
            onDone?.();
            onClose?.();
          }}
        />
      </DialogContent>
    </Dialog>
  );
}
