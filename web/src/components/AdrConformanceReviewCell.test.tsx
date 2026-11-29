import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { renderWithProviders, screen } from "../test/render";
import { usePinnedBrowserTimeZone } from "../test/timeZone";
import AdrConformanceReviewCell from "./AdrConformanceReviewCell";

const LATEST = { verdict: "PASS", checkedAt: Date.UTC(2026, 10, 20, 9, 15), reporter: "Ann Reviewer", evidenceUrl: "https://evidence.example/run/1" };

describe("AdrConformanceReviewCell", () => {
  usePinnedBrowserTimeZone("UTC");
  // Only the clock is faked (react-query and Testing Library keep their timers): noon UTC on 2026-11-29.
  beforeEach(() => vi.useFakeTimers({ toFake: ["Date"], now: Date.UTC(2026, 10, 29, 12, 0) }));
  afterEach(() => vi.useRealTimers());

  test("a result reads as its verdict, who reported it and when, with its evidence as a link labelled by host", () => {
    renderWithProviders(<AdrConformanceReviewCell latest={LATEST} dueOn="2026-12-02" status="COMPLIANT" />);
    expect(screen.getByText("Passed")).toBeInTheDocument();
    expect(screen.getByText("Ann Reviewer")).toBeInTheDocument();
    expect(screen.getByText("Ann Reviewer").parentElement).toHaveTextContent("by Ann Reviewer, 2026-11-20 09:15");
    expect(screen.getByText("Review due in 3 days")).toBeInTheDocument();
    const link = screen.getByRole("link", { name: /Evidence \(evidence\.example\)/ });
    expect(link).toHaveAttribute("href", "https://evidence.example/run/1");
    expect(link).toHaveAttribute("target", "_blank");
    expect(link).toHaveAttribute("rel", "noopener noreferrer");
    expect(link).toHaveTextContent("Evidence (evidence.example) (opens in a new tab)");
  });

  test("an evidence address that is not a plain http(s) link is not drawn at all, nor is a missing one", () => {
    const refused = ["javascript:alert(1)", "data:text/html,x", "https:evil", "https://user:pw@evidence.example/1", " https://evidence.example/1", "//evidence.example/1", ""];
    for (const evidenceUrl of refused) {
      const { unmount } = renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, evidenceUrl }} dueOn={null} status="COMPLIANT" />);
      expect(screen.getByText("Passed")).toBeInTheDocument();
      expect(screen.queryByRole("link"), evidenceUrl).not.toBeInTheDocument();
      expect(document.body).not.toHaveTextContent("evidence.example");
      unmount();
    }
    renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, evidenceUrl: null }} dueOn={null} status="COMPLIANT" />);
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  test("the host is the one the browser will open: a lookalike in the path or userinfo never reaches the label", () => {
    renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, evidenceUrl: "https://evil.example/https://ci.example.com/run" }} dueOn={null} status="COMPLIANT" />);
    expect(screen.getByRole("link")).toHaveTextContent("Evidence (evil.example)");
  });

  test("with no evidence link but a host the evidence is plain text: no anchor, and a long host is drawn from its end", () => {
    const { unmount } = renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, evidenceUrl: null, evidenceHost: "ci.example.com" }} dueOn={null} status="COMPLIANT" />);
    expect(screen.getByText("Evidence:")).toBeInTheDocument();
    expect(screen.getByText("Evidence:").textContent).toBe("Evidence: ci.example.com");
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    unmount();
    const long = `${"prefix.".repeat(20)}registrable.example.com`;
    renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, evidenceUrl: null, evidenceHost: long }} dueOn={null} status="COMPLIANT" />);
    expect(screen.getByText(`…${long.slice(-60)}`)).toBeInTheDocument();
    expect(screen.queryByText(long)).not.toBeInTheDocument();
  });

  test("an evidence address the gate refuses falls back to the host text; neither means nothing is drawn", () => {
    const { unmount } = renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, evidenceUrl: "javascript:alert(1)", evidenceHost: "ci.example.com" }} dueOn={null} status="COMPLIANT" />);
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    expect(screen.getByText("Evidence:").textContent).toBe("Evidence: ci.example.com");
    unmount();
    renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, evidenceUrl: null, evidenceHost: null }} dueOn={null} status="COMPLIANT" />);
    expect(screen.queryByText(/Evidence/)).not.toBeInTheDocument();
  });

  test("a long host in a link label is cut from its start, never its end", () => {
    const long = `${"prefix.".repeat(20)}registrable.example.com`;
    renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, evidenceUrl: `https://${long}/run` }} dueOn={null} status="COMPLIANT" />);
    expect(screen.getByRole("link")).toHaveTextContent(`Evidence (…${long.slice(-60)})`);
  });

  test("a failed result is its own verdict", () => {
    renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, verdict: "FAIL" }} dueOn={null} status="NON_COMPLIANT" />);
    expect(screen.getByText("Failed")).toBeInTheDocument();
    expect(screen.queryByText(/Review due/)).not.toBeInTheDocument();
  });

  test("a verdict we do not know is shown as the token, clamped, in text, and an empty one as 'Other result'", () => {
    const { unmount } = renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, verdict: `<b>${"V".repeat(60)}</b>` }} dueOn={null} status="UNKNOWN" />);
    expect(screen.getByText(`<b>${"V".repeat(29)}…`)).toBeInTheDocument();
    expect(document.querySelector("b")).toBeNull();
    unmount();
    renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, verdict: "" }} dueOn={null} status="UNKNOWN" />);
    expect(screen.getByText("Other result")).toBeInTheDocument();
  });

  test("a verdict of whitespace only is no token: it reads as 'Other result', not as an empty badge", () => {
    renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, verdict: " \t  " }} dueOn={null} status="UNKNOWN" />);
    expect(screen.getByText("Other result")).toBeInTheDocument();
  });

  test("the reporter is a text node, clamped; a missing reporter or time leaves out the words that would need them", () => {
    const { unmount } = renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, reporter: `<img src=x onerror=alert(1)>${"R".repeat(200)}` }} dueOn={null} status="COMPLIANT" />);
    expect(screen.getByText(/^<img src=x onerror=alert\(1\)>R+…$/)).toBeInTheDocument();
    expect(document.querySelector("img")).toBeNull();
    unmount();
    const none = renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, reporter: null }} dueOn={null} status="COMPLIANT" />);
    expect(screen.getByText("2026-11-20 09:15")).toBeInTheDocument();
    expect(screen.queryByText(/by/)).not.toBeInTheDocument();
    none.unmount();
    renderWithProviders(<AdrConformanceReviewCell latest={{ ...LATEST, reporter: undefined, checkedAt: 9e18 }} dueOn={null} status="COMPLIANT" />);
    expect(screen.getByText("Passed")).toBeInTheDocument();
    expect(screen.queryByText(/by|\d{4}-/)).not.toBeInTheDocument();
  });

  test("a STALE record is overdue by its status, with the count the date gives", () => {
    renderWithProviders(<AdrConformanceReviewCell latest={LATEST} dueOn="2026-11-26" status="STALE" />);
    expect(screen.getByText("Review overdue by 3 days")).toBeInTheDocument();
  });

  test("a STALE record whose due date this clock has not reached is still overdue, without a count", () => {
    renderWithProviders(<AdrConformanceReviewCell latest={LATEST} dueOn="2026-12-24" status="STALE" />);
    expect(screen.getByText("Review overdue")).toBeInTheDocument();
  });

  test("a compliant record never reads overdue, even when the date has passed on this clock", () => {
    renderWithProviders(<AdrConformanceReviewCell latest={LATEST} dueOn="2026-11-01" status="COMPLIANT" />);
    expect(screen.getByText("Review due today")).toBeInTheDocument();
    expect(screen.queryByText(/overdue/)).not.toBeInTheDocument();
  });

  test("never reviewed with a due date says so and when it is due; with neither it is a dash", () => {
    const { unmount } = renderWithProviders(<AdrConformanceReviewCell latest={null} dueOn="2026-11-30" status="UNKNOWN" />);
    expect(screen.getByText("Not reviewed yet")).toBeInTheDocument();
    expect(screen.getByText("Review due in 1 day")).toBeInTheDocument();
    unmount();
    renderWithProviders(<AdrConformanceReviewCell latest={null} dueOn={null} status="UNKNOWN" />);
    expect(screen.getByText("—")).toBeInTheDocument();
    expect(screen.queryByText("Not reviewed yet")).not.toBeInTheDocument();
  });

  test("an exempt record shows its result but no due line", () => {
    renderWithProviders(<AdrConformanceReviewCell latest={LATEST} dueOn="2026-11-01" status="EXEMPT" />);
    expect(screen.getByText("Passed")).toBeInTheDocument();
    expect(screen.queryByText(/^Review /)).not.toBeInTheDocument();
  });
});
