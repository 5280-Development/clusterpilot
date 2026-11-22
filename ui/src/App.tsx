import { BrowserRouter, Route, Routes } from "react-router";
import { TopBar } from "@/components/shell/TopBar";
import { Sidebar } from "@/components/shell/Sidebar";
import { TabBar } from "@/components/shell/TabBar";
import { KindPage } from "@/pages/KindPage";
import { SearchPage } from "@/pages/SearchPage";

function EmptyPane() {
  return (
    <div className="flex h-full items-center justify-center text-sm text-muted-foreground">
      Pick a kind in the sidebar to open a tab.
    </div>
  );
}

function DetailStub() {
  return (
    <div className="p-4 text-sm text-muted-foreground">
      Detail view lands in REQ-005.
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
              <Route path="/r/:kind/:namespace/:name" element={<DetailStub />} />
              <Route path="/search" element={<SearchPage />} />
            </Routes>
          </div>
        </main>
      </div>
    </div>
  );
}

export function App() {
  return (
    <BrowserRouter>
      <AppRoutes />
    </BrowserRouter>
  );
}
