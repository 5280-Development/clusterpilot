import { useMemo } from "react";
import { BrowserRouter, Route, Routes } from "react-router";
import { TopBar } from "@/components/shell/TopBar";
import { Sidebar } from "@/components/shell/Sidebar";
import { TabBar } from "@/components/shell/TabBar";
import { KindPage } from "@/pages/KindPage";
import { SearchPage } from "@/pages/SearchPage";
import { DetailPage } from "@/pages/DetailPage";
import { LogsPage } from "@/pages/LogsPage";
import { ExecPage } from "@/pages/ExecPage";
import { HelmDetailPage, HelmPage } from "@/pages/HelmPage";
import { ForwardsPage } from "@/pages/ForwardsPage";
import { MetricsPage } from "@/pages/MetricsPage";
import { CpPage } from "@/pages/CpPage";
import { SocketContext, wsUrl } from "@/ws/context";
import { AuthGate } from "@/components/auth/AuthGate";
import { KvSocket } from "@/ws/client";

function EmptyPane() {
  return (
    <div className="flex h-full items-center justify-center text-sm text-muted-foreground">
      Pick a kind in the sidebar to open a tab.
    </div>
  );
}

export function AppRoutes() {
  return (
    <div className="flex h-screen flex-col">
      <TopBar />
      <div className="flex min-h-0 flex-1">
        <Sidebar />
        <main className="flex min-w-0 flex-1 flex-col">
          <TabBar />
          <div className="min-h-0 flex-1 overflow-auto">
            <Routes>
              <Route path="/" element={<EmptyPane />} />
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
              <Route path="/search" element={<SearchPage />} />
            </Routes>
          </div>
        </main>
      </div>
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
