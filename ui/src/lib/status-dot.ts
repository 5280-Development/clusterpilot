/** Tailwind class for a connection-status dot shared by the picker and connect page. */
export function statusDot(status?: string) {
  switch (status) {
    case "CONNECTED":
      return "bg-emerald-500";
    case "RECONNECTING":
      return "bg-amber-500";
    default:
      return "bg-muted-foreground/50";
  }
}
