import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router";
import { CommandPalette } from "./CommandPalette";
import { useShell } from "@/stores/shell";
import { useTabs } from "@/stores/tabs";

const KINDS = [
  { kind: "deployments", kindName: "Deployment", namespaced: true },
  { kind: "pods", kindName: "Pod", namespaced: true },
];

function renderPalette() {
  const qc = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter>
        <CommandPalette />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe("CommandPalette", () => {
  beforeEach(() => {
    useShell.setState({ context: "minikube", namespace: null, globalFilter: "" });
    useTabs.setState({ tabs: [], activeId: null });
    vi.stubGlobal(
      "fetch",
      vi.fn(() =>
        Promise.resolve(
          new Response(JSON.stringify(KINDS), { status: 200 }),
        ),
      ),
    );
  });
  afterEach(() => vi.unstubAllGlobals());

  it("opens on Cmd+K and lists kinds and tools", async () => {
    renderPalette();
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();

    await userEvent.keyboard("{Meta>}k{/Meta}");
    expect(await screen.findByPlaceholderText(/jump to/i)).toBeInTheDocument();
    expect(await screen.findByText("Pod")).toBeInTheDocument();
    expect(screen.getByText("Health")).toBeInTheDocument();
  });

  it("filters items by query and opens a kind on Enter", async () => {
    renderPalette();
    await userEvent.keyboard("{Meta>}k{/Meta}");
    const input = await screen.findByPlaceholderText(/jump to/i);
    await userEvent.type(input, "deploy");
    expect(screen.queryByText("Pod")).not.toBeInTheDocument();

    await userEvent.keyboard("{Enter}");
    expect(useTabs.getState().tabs[0]?.kind).toBe("deployments");
    await waitFor(() =>
      expect(
        screen.queryByPlaceholderText(/jump to/i),
      ).not.toBeInTheDocument(),
    );
  });

  it("Escape closes the palette", async () => {
    renderPalette();
    await userEvent.keyboard("{Meta>}k{/Meta}");
    await screen.findByPlaceholderText(/jump to/i);
    await userEvent.keyboard("{Escape}");
    expect(
      screen.queryByPlaceholderText(/jump to/i),
    ).not.toBeInTheDocument();
  });

  it("shows live resource hits from /search while typing", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    try {
      vi.stubGlobal(
        "fetch",
        vi.fn((input: RequestInfo | URL) => {
          const url = input instanceof Request ? input.url : String(input);
          if (url.includes("/search")) {
            return Promise.resolve(
              new Response(
                JSON.stringify([
                  {
                    kind: "pods",
                    kindName: "Pod",
                    namespace: "default",
                    name: "web-abc",
                  },
                ]),
                { status: 200 },
              ),
            );
          }
          return Promise.resolve(
            new Response(JSON.stringify(KINDS), { status: 200 }),
          );
        }),
      );
      renderPalette();
      await user.keyboard("{Meta>}k{/Meta}");
      const input = await screen.findByPlaceholderText(/jump to/i);
      await user.type(input, "web");
      vi.advanceTimersByTime(300);

      const hit = await screen.findByRole("option", { name: /Pod\/web-abc/ });
      await user.click(hit);
      expect(useTabs.getState().tabs[0]?.kind).toBe("pods");
    } finally {
      vi.useRealTimers();
    }
  });
});
