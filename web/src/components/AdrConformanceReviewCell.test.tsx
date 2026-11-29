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

  test("a result reads as its verdict, who reported it and when; the evidence address is not drawn as a link", () => {
    renderWithProviders(<AdrConformanceReviewCell latest={LATEST} dueOn="2026-12-02" status="COMPLIANT" />);
    expect(screen.getByText("Passed")).toBeInTheDocument();
    expect(screen.getByText("Ann Reviewer")).toBeInTheDocument();
    expect(screen.getByText("Ann Reviewer").parentElement).toHaveTextContent("by Ann Reviewer, 2026-11-20 09:15");
    expect(screen.getByText("Review due in 3 days")).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    expect(document.body).not.toHaveTextContent("evidence.example");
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
