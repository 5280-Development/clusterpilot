import { cn } from "@/lib/utils";

interface IconProps {
  className?: string;
}

/** ClusterPilot mark — a helm wheel whose handles are cluster nodes. */
export function AppIcon({ className }: IconProps) {
  return (
    <svg
      viewBox="0 0 32 32"
      className={cn("size-4", className)}
      aria-hidden="true"
    >
      <g
        stroke="currentColor"
        strokeWidth="2"
        fill="none"
        strokeLinecap="round"
      >
        <circle cx="16" cy="16" r="10.5" />
        <circle cx="16" cy="16" r="3" fill="currentColor" stroke="none" />
        <path d="M16 13V5.6M16 26.4V19M13 16H5.6M26.4 16H19M13.9 13.9 8.7 8.7M18.1 18.1l5.2 5.2M18.1 13.9l5.2-5.2M13.9 18.1l-5.2 5.2" />
      </g>
      <g fill="currentColor">
        <circle cx="16" cy="4" r="2" />
        <circle cx="28" cy="16" r="2" />
        <circle cx="16" cy="28" r="2" />
        <circle cx="4" cy="16" r="2" />
        <circle cx="24.5" cy="7.5" r="2" />
        <circle cx="24.5" cy="24.5" r="2" />
        <circle cx="7.5" cy="24.5" r="2" />
        <circle cx="7.5" cy="7.5" r="2" />
      </g>
    </svg>
  );
}

/** Tree-panel mark — a rail with branch ticks ending in leaf nodes. */
export function TreeIcon({ className }: IconProps) {
  return (
    <svg
      viewBox="0 0 16 16"
      className={cn("size-4", className)}
      aria-hidden="true"
    >
      <g
        stroke="currentColor"
        strokeWidth="1.5"
        fill="none"
        strokeLinecap="round"
      >
        <path d="M3 2v12" />
        <path d="M3 4h5" />
        <path d="M3 8h5" />
        <path d="M3 12h5" />
      </g>
      <g fill="currentColor">
        <rect x="8.5" y="2.5" width="3" height="3" rx="1" />
        <rect x="8.5" y="6.5" width="3" height="3" rx="1" />
        <rect x="8.5" y="10.5" width="3" height="3" rx="1" />
      </g>
    </svg>
  );
}
