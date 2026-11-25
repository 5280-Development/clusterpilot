import { usePrefs } from "./prefs";

describe("prefs store", () => {
  beforeEach(() => {
    localStorage.clear();
    usePrefs.setState({ favorites: [], recents: [], collapsed: [] });
  });

  it("toggles a favorite and persists it", () => {
    usePrefs.getState().toggleFavorite("pods");

    expect(usePrefs.getState().favorites).toContain("pods");
    const persisted = JSON.parse(
      localStorage.getItem("clusterpilot:prefs") ?? "{}",
    ) as { state: { favorites: string[] } };
    expect(persisted.state.favorites).toContain("pods");

    usePrefs.getState().toggleFavorite("pods");
    expect(usePrefs.getState().favorites).not.toContain("pods");
  });

  it("records recents newest-first, deduplicated and capped", () => {
    const { pushRecent } = usePrefs.getState();
    pushRecent("pods");
    pushRecent("nodes");
    pushRecent("pods");

    expect(usePrefs.getState().recents).toEqual(["pods", "nodes"]);

    for (let i = 0; i < 15; i++) pushRecent(`kind-${i}`);
    expect(usePrefs.getState().recents.length).toBeLessThanOrEqual(10);
  });

  it("persists collapsed groups", () => {
    usePrefs.getState().toggleCollapsed("Network");

    expect(usePrefs.getState().collapsed).toContain("Network");
    const persisted = JSON.parse(
      localStorage.getItem("clusterpilot:prefs") ?? "{}",
    ) as { state: { collapsed: string[] } };
    expect(persisted.state.collapsed).toContain("Network");
  });
});
