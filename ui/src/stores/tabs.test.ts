import { useTabs } from "./tabs";

describe("tab store", () => {
  beforeEach(() => {
    useTabs.setState({ tabs: [], activeId: null });
  });

  it("reuses the unpinned scratch tab across kinds", () => {
    const { openTab } = useTabs.getState();
    openTab({ kind: "pods", namespace: "default" });
    openTab({ kind: "deployments" });
    const id = openTab({ kind: "services", namespace: "kube-system" });

    expect(useTabs.getState().tabs).toHaveLength(1);
    expect(useTabs.getState().tabs[0]).toMatchObject({
      kind: "services",
      namespace: "kube-system",
      pinned: false,
    });
    expect(useTabs.getState().activeId).toBe(id);
  });

  it("activates an existing tab instead of repurposing", () => {
    const { openTab, pinTab } = useTabs.getState();
    const pinned = openTab({ kind: "pods", namespace: "default" });
    pinTab(pinned);
    openTab({ kind: "nodes" });

    const again = openTab({ kind: "pods", namespace: "default" });

    expect(again).toBe(pinned);
    expect(useTabs.getState().tabs).toHaveLength(2);
    expect(useTabs.getState().activeId).toBe(pinned);
  });

  it("opens a new scratch tab when every tab is pinned", () => {
    const { openTab, pinTab } = useTabs.getState();
    const pinned = openTab({ kind: "pods" });
    pinTab(pinned);

    const scratch = openTab({ kind: "nodes" });

    expect(useTabs.getState().tabs).toHaveLength(2);
    expect(scratch).not.toBe(pinned);
    expect(useTabs.getState().activeId).toBe(scratch);
  });

  it("repurposes the scratch tab while a pinned tab is active", () => {
    const { openTab, pinTab } = useTabs.getState();
    const pods = openTab({ kind: "pods" });
    pinTab(pods);
    const scratch = openTab({ kind: "nodes" });
    useTabs.getState().setActive(pods); // active is the pinned tab

    const id = openTab({ kind: "services" });

    const tabs = useTabs.getState().tabs;
    expect(tabs).toHaveLength(2);
    expect(tabs.find((t) => t.id === id)?.kind).toBe("services");
    expect(tabs.some((t) => t.id === scratch)).toBe(false); // repurposed, not added
    expect(useTabs.getState().activeId).toBe(id);
  });

  it("keeps the repurposed tab in its strip position", () => {
    const { openTab, pinTab } = useTabs.getState();
    const pods = openTab({ kind: "pods" });
    pinTab(pods);
    openTab({ kind: "nodes" });

    openTab({ kind: "services" });

    expect(useTabs.getState().tabs.map((t) => t.kind)).toEqual([
      "pods",
      "services",
    ]);
  });

  it("pin survives close-others", () => {
    const { openTab, pinTab, closeOthers } = useTabs.getState();
    const keep = openTab({ kind: "pods", namespace: "default" });
    pinTab(keep);
    openTab({ kind: "nodes" });
    openTab({ kind: "services" });

    closeOthers(keep);

    expect(useTabs.getState().tabs.map((t) => t.id)).toEqual([keep]);
  });

  it("closing the active tab activates a neighbor", () => {
    const { openTab, pinTab, closeTab } = useTabs.getState();
    const a = openTab({ kind: "pods" });
    pinTab(a);
    const b = openTab({ kind: "nodes" });
    useTabs.getState().setActive(b);

    closeTab(b);

    expect(useTabs.getState().activeId).toBe(a);
    expect(useTabs.getState().tabs).toHaveLength(1);
  });
});

describe("pin/unpin", () => {
  beforeEach(() => {
    useTabs.setState({ tabs: [], activeId: null });
  });

  it("unpins a pinned tab", () => {
    const { openTab, pinTab } = useTabs.getState();
    const id = openTab({ kind: "pods" });
    pinTab(id);
    expect(useTabs.getState().tabs[0]?.pinned).toBe(true);

    pinTab(id);
    expect(useTabs.getState().tabs[0]?.pinned).toBe(false);
  });

  it("pinned tabs order ahead of unpinned", () => {
    const { openTab, pinTab } = useTabs.getState();
    const pods = openTab({ kind: "pods" });
    pinTab(pods);
    const svc = openTab({ kind: "services" });
    pinTab(svc);
    openTab({ kind: "nodes" });

    expect(useTabs.getState().tabs.map((t) => t.kind)).toEqual([
      "pods",
      "services",
      "nodes",
    ]);
  });

  it("refuses to close a pinned tab", () => {
    const { openTab, pinTab, closeTab } = useTabs.getState();
    const id = openTab({ kind: "pods" });
    pinTab(id);

    closeTab(id);

    expect(useTabs.getState().tabs).toHaveLength(1);
  });
});
