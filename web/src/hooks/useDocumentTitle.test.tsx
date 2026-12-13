import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { afterEach, describe, expect, test } from "vitest";
import { useDocumentTitle } from "./useDocumentTitle";
import i18n from "../i18n";
import { renderWithProviders } from "../test/render";

function Page({ title }: { title: string }) {
  useDocumentTitle(title);
  return null;
}

/** Busy-waits, so a render outlasts the scheduler's 5 ms time slice. */
function spin(ms: number): void {
  const end = performance.now() + ms;
  while (performance.now() < end) {
    // busy-wait
  }
}

describe("useDocumentTitle", () => {
  afterEach(() => {
    document.title = "";
  });

  test("titles the tab '{page} · Hammurabi' while the page is mounted and follows a change", () => {
    const { rerender, unmount } = renderWithProviders(<Page title="Users" />);
    expect(document.title).toBe("Users · Hammurabi");
    rerender(<Page title="Teams" />);
    expect(document.title).toBe("Teams · Hammurabi");
    unmount();
    expect(document.title).toBe("Hammurabi");
  });

  test("an empty title leaves the bare brand", () => {
    renderWithProviders(<Page title="" />);
    expect(document.title).toBe("Hammurabi");
  });

  test("a page titled with the brand itself is not doubled, in either language", async () => {
    renderWithProviders(<Page title="Hammurabi" />);
    expect(document.title).toBe("Hammurabi");
    await i18n.changeLanguage("pl");
    try {
      renderWithProviders(<Page title="Użytkownicy" />);
      expect(document.title).toBe("Użytkownicy · Hammurabi");
    } finally {
      await i18n.changeLanguage("en");
    }
  });

  test("the title is set in the commit that paints the page, not a scheduler task later", async () => {
    // A commit heavier than one scheduler time slice (5 ms) makes React yield BEFORE its passive effects, so a passive effect
    // would leave the previous title in place while the page's DOM (and a MutationObserver) is already visible.
    function Heavy() {
      spin(20);
      return <h2>Heavy page</h2>;
    }
    const host = document.createElement("div");
    document.body.append(host);
    const actEnv = globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean };
    const wasActEnv = actEnv.IS_REACT_ACT_ENVIRONMENT;
    actEnv.IS_REACT_ACT_ENVIRONMENT = false; // render outside act: the real scheduler decides when effects run
    const root = createRoot(host);
    try {
      const painted = new Promise<void>((resolve) => {
        new MutationObserver(() => resolve()).observe(host, { childList: true, subtree: true });
      });
      document.title = "stale";
      root.render(
        <StrictMode>
          <Heavy />
          <Page title="Heavy" />
        </StrictMode>,
      );
      await painted;
      expect(document.title).toBe("Heavy · Hammurabi");
    } finally {
      root.unmount();
      host.remove();
      actEnv.IS_REACT_ACT_ENVIRONMENT = wasActEnv;
    }
  });
});
