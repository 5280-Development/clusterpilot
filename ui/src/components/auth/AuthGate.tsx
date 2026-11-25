import { useEffect } from "react";
import { useMe } from "@/hooks/api";
import { useShell } from "@/stores/shell";

/**
 * Mode gate (REQ-009): `/api/me` distinguishes local (authenticated:false,
 * anonymous allowed) from hosted. A 401 — at boot or mid-session — means a
 * hosted deployment with no valid session and renders a sign-in screen
 * instead of a dead UI.
 */
export function AuthGate({ children }: { children: React.ReactNode }) {
  const { data: me, isLoading, error } = useMe();
  const setMode = useShell((s) => s.setMode);

  useEffect(() => {
    if (me) setMode(me.authenticated ? "hosted" : "local");
  }, [me, setMode]);

  useEffect(() => {
    // Mid-session expiry: the API wrapper signals 401s globally.
    const on401 = () => {
      try {
        window.location.assign("/oauth2/authorization/clusterpilot");
      } catch {
        // jsdom can't navigate — tests assert the sign-in screen instead
      }
    };
    window.addEventListener("clusterpilot:unauthorized", on401);
    return () => window.removeEventListener("clusterpilot:unauthorized", on401);
  }, []);

  if (isLoading) {
    return (
      <div className="flex h-screen items-center justify-center text-sm text-muted-foreground">
        Loading…
      </div>
    );
  }
  if (error) {
    return (
      <div className="flex h-screen flex-col items-center justify-center gap-3">
        <p className="text-sm">Sign in required</p>
        <a
          href="/oauth2/authorization/clusterpilot"
          className="rounded-md bg-primary px-4 py-2 text-sm text-primary-foreground"
        >
          Sign in with SSO
        </a>
      </div>
    );
  }
  return <>{children}</>;
}
