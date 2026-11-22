import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter, Routes, Route, useLocation } from "react-router";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { TabBar } from "./TabBar";
import { useTabs } from "@/stores/tabs";

function LocationProbe() {
  const loc = useLocation();
  return <div data-testid="location">{loc.pathname + loc.search}</div>;
}

function renderBar() {
  const qc = new QueryClient();
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter initialEntries={["/"]}>
        <TabBar />
        <LocationProbe />
        <Routes>
          <Route path="/k/:kind" element={<div>list pane</div>} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe("TabBar", () => {
  beforeEach(() => {
    useTabs.setState({ tabs: [], activeId: null });
  });

  it("renders open tabs and navigates on click", async () => {
    const { openTab } = useTabs.getState();
    openTab({ kind: "pods" });
    openTab({ kind: "nodes" });
    renderBar();

    await userEvent.click(screen.getByRole("tab", { name: /^pods$/ }));

    expect(useTabs.getState().activeId).toBe("pods");
    await waitFor(() =>
      expect(screen.getByTestId("location")).toHaveTextContent("/k/pods"),
    );
  });

  it("close button removes a tab", async () => {
    const { openTab } = useTabs.getState();
    openTab({ kind: "pods" });
    renderBar();

    await userEvent.click(
      screen.getByRole("button", { name: /close pods/i }),
    );

    expect(useTabs.getState().tabs).toHaveLength(0);
  });

  it("pin button marks a tab pinned", async () => {
    const { openTab } = useTabs.getState();
    openTab({ kind: "pods" });
    renderBar();

    await userEvent.click(screen.getByRole("button", { name: /pin pods/i }));

    expect(useTabs.getState().tabs[0]?.pinned).toBe(true);
  });
});
