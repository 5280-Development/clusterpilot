import { lazy, Suspense, useMemo } from "react";
import { BrowserRouter, Navigate, Route, Routes } from "react-router";
import { TopBar } from "@/components/shell/TopBar";
import { Sidebar } from "@/components/shell/Sidebar";
import { TabBar } from "@/components/shell/TabBar";
import { KindPage } from "@/pages/KindPage";
import { SearchPage } from "@/pages/SearchPage";
import { LogsPage } from "@/pages/LogsPage";

// xterm + CodeMirror are the heavy deps — terminal/detail/tools pages
// split off the main chunk
const DetailPage = lazy(() =>
  import("@/pages/DetailPage").then((m) => ({ default: m.DetailPage })),
);
const ExecPage = lazy(() =>
  import("@/pages/ExecPage").then((m) => ({ default: m.ExecPage })),
);
const HelmPage = lazy(() =>
  import("@/pages/HelmPage").then((m) => ({ default: m.HelmPage })),
);
const HelmDetailPage = lazy(() =>
  import("@/pages/HelmPage").then((m) => ({ default: m.HelmDetailPage })),
);
const ForwardsPage = lazy(() =>
  import("@/pages/ForwardsPage").then((m) => ({ default: m.ForwardsPage })),
);
const MetricsPage = lazy(() =>
  import("@/pages/MetricsPage").then((m) => ({ default: m.MetricsPage })),
);
const CpPage = lazy(() =>
  import("@/pages/CpPage").then((m) => ({ default: m.CpPage })),
);
const HealthPage = lazy(() =>
  import("@/pages/HealthPage").then((m) => ({ default: m.HealthPage })),
);
const BoardPage = lazy(() =>
  import("@/pages/BoardPage").then((m) => ({ default: m.BoardPage })),
);
const ConnectPage = lazy(() =>
  import("@/pages/ConnectPage").then((m) => ({ default: m.ConnectPage })),
);
const KubeconfigsPage = lazy(() =>
  import("@/pages/KubeconfigsPage").then((m) => ({
    default: m.KubeconfigsPage,
  })),
);
const NamespacesPage = lazy(() =>
  import("@/pages/NamespacesPage").then((m) => ({
    default: m.NamespacesPage,
  })),
);
import { SocketContext, wsUrl } from "@/ws/context";
import { AuthGate } from "@/components/auth/AuthGate";
import { useClusters } from "@/hooks/api";
import { KvSocket } from "@/ws/client";
import { CommandPalette } from "@/components/shell/CommandPalette";
import { Toaster } from "@/components/shell/Toaster";
import { ErrorBoundary } from "@/components/ErrorBoundary";

function EmptyPane() {
  return (
    <div className="flex h-full items-center justify-center text-sm text-muted-foreground">
      Pick a kind in the sidebar to open a tab.
    </div>
  );
}

/** Landing route — board when anything is connected, cluster picker otherwise. */
function StartRedirect() {
  const { data: clusters } = useClusters();
  if (clusters === undefined) return <EmptyPane />;
  const connected = clusters.some((c) => c.status === "CONNECTED");
  return <Navigate to={connected ? "/board" : "/connect"} replace />;
}

export function AppRoutes() {
  return (
    <div className="flex h-screen flex-col">
      <TopBar />
      <div className="flex min-h-0 flex-1">
        <Sidebar />
        <main className="flex min-w-0 flex-1 flex-col">
          <TabBar />
          <div className="min-h-0 flex-1 overflow-hidden">
            <Suspense
              fallback={
                <div className="p-4 text-sm text-muted-foreground">Loading…</div>
              }
            >
            <ErrorBoundary>
            <Routes>
              <Route path="/" element={<StartRedirect />} />
              <Route path="/k/:kind" element={<KindPage />} />
              <Route path="/r/:kind/:namespace/:name" element={<DetailPage />} />
              <Route path="/logs/:kind/:namespace/:name" element={<LogsPage />} />
              <Route path="/exec/:kind/:namespace/:name" element={<ExecPage />} />
              <Route path="/attach/:kind/:namespace/:name" element={<ExecPage />} />
              <Route path="/cp/:kind/:namespace/:name" element={<CpPage />} />
              <Route path="/helm" element={<HelmPage />} />
              <Route path="/helm/:namespace/:name" element={<HelmDetailPage />} />
              <Route path="/forwards" element={<ForwardsPage />} />
              <Route path="/metrics" element={<MetricsPage />} />
              <Route path="/health" element={<HealthPage />} />
              <Route path="/board" element={<BoardPage />} />
              <Route path="/connect" element={<ConnectPage />} />
              <Route path="/namespaces" element={<NamespacesPage />} />
              <Route path="/kubeconfigs" element={<KubeconfigsPage />} />
              <Route path="/search" element={<SearchPage />} />
            </Routes>
            </ErrorBoundary>
            </Suspense>
          </div>
        </main>
      </div>
      <CommandPalette />
      <Toaster />
    </div>
  );
}

export function App() {
  const socket = useMemo(() => new KvSocket(wsUrl()), []);
  return (
    <SocketContext.Provider value={socket}>
      <BrowserRouter>
        <AuthGate>
          <AppRoutes />
        </AuthGate>
      </BrowserRouter>
    </SocketContext.Provider>
  );
}
