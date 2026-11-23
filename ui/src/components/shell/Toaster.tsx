import { useEffect } from "react";
import { X } from "lucide-react";
import { useToasts } from "@/stores/toast";
import { cn } from "@/lib/utils";

const TTL_MS = 5000;

function ToastItem({ id }: { id: number }) {
  const toast = useToasts((s) => s.toasts.find((t) => t.id === id));
  const dismiss = useToasts((s) => s.dismiss);

  useEffect(() => {
    const t = setTimeout(() => dismiss(id), TTL_MS);
    return () => clearTimeout(t);
  }, [id, dismiss]);

  if (!toast) return null;
  return (
    <div
      role="status"
      className={cn(
        "pointer-events-auto flex w-72 items-start gap-2 rounded-md border bg-card p-3 text-sm shadow-lg",
        toast.variant === "error" && "border-red-500/50",
      )}
    >
      <div className="min-w-0 flex-1">
        <p
          className={cn(
            "font-medium",
            toast.variant === "error" && "text-red-400",
          )}
        >
          {toast.title}
        </p>
        {toast.description && (
          <p className="mt-0.5 truncate text-xs text-muted-foreground">
            {toast.description}
          </p>
        )}
      </div>
      <button
        aria-label="dismiss"
        className="rounded-sm p-0.5 hover:bg-accent"
        onClick={() => dismiss(id)}
      >
        <X className="size-3.5" />
      </button>
    </div>
  );
}

export function Toaster() {
  const toasts = useToasts((s) => s.toasts);
  return (
    <div className="pointer-events-none fixed bottom-3 right-3 z-50 flex flex-col gap-2">
      {toasts.map((t) => (
        <ToastItem key={t.id} id={t.id} />
      ))}
    </div>
  );
}
