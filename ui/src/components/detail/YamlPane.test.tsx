import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { YamlPane } from "./YamlPane";

const DIFF = { diff: "- a\n+ b", patch: { spec: { replicas: 2 } }, changed: true };

function renderPane() {
  const qc = new QueryClient();
  return render(
    <QueryClientProvider client={qc}>
      <YamlPane
        context="minikube"
        kind="deployments"
        namespace="default"
        name="web"
        yaml={"apiVersion: apps/v1\nkind: Deployment\n"}
      />
    </QueryClientProvider>,
  );
}

describe("YamlPane", () => {
  beforeEach(() => {
    vi.stubGlobal(
      "fetch",
      vi.fn((input: RequestInfo | URL) => {
        const url = input instanceof Request ? input.url : String(input);
        if (url.includes("/yaml/diff"))
          return Promise.resolve(
            new Response(JSON.stringify(DIFF), { status: 200 }),
          );
        if (new URL(url).pathname.endsWith("/yaml"))
          return Promise.resolve(
            new Response(JSON.stringify({ yaml: "updated" }), { status: 200 }),
          );
        return Promise.resolve(new Response("{}", { status: 404 }));
      }),
    );
  });

  afterEach(() => vi.unstubAllGlobals());

  it("shows the yaml document", () => {
    renderPane();
    expect(screen.getByRole("textbox")).toHaveValue(
      "apiVersion: apps/v1\nkind: Deployment\n",
    );
  });

  it("save runs diff then applies the returned patch", async () => {
    const fetchMock = vi.mocked(fetch);
    renderPane();

    await userEvent.click(screen.getByRole("textbox"));
    await userEvent.keyboard("x");
    await userEvent.click(screen.getByRole("button", { name: /save/i }));

    const urls = fetchMock.mock.calls.map(([u]) =>
      u instanceof Request ? u.url : String(u),
    );
    const diffIdx = urls.findIndex((u) => u.includes("/yaml/diff"));
    const patchIdx = urls.findIndex(
      (u, i) => i > diffIdx && new URL(u).pathname.endsWith("/yaml"),
    );
    expect(diffIdx).toBeGreaterThanOrEqual(0);
    expect(patchIdx).toBeGreaterThan(diffIdx);

    const patchReq = fetchMock.mock.calls[patchIdx]?.[0] as Request;
    expect(patchReq.method).toBe("PATCH");
    expect(await patchReq.text()).toContain('"patch"');
  });

  it("surfaces the server error body on failure", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn((input: RequestInfo | URL) => {
        const url = input instanceof Request ? input.url : String(input);
        if (url.includes("/yaml/diff"))
          return Promise.resolve(
            new Response(JSON.stringify({ error: "conflict: field managed" }), {
              status: 409,
            }),
          );
        return Promise.resolve(new Response("{}", { status: 200 }));
      }),
    );

    renderPane();
    await userEvent.click(screen.getByRole("textbox"));
    await userEvent.keyboard("x");
    await userEvent.click(screen.getByRole("button", { name: /save/i }));

    expect(
      await screen.findByText(/conflict: field managed/),
    ).toBeInTheDocument();
  });
});
