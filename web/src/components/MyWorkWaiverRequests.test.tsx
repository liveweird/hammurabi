import { describe, expect, test } from "vitest";
import type { AdrMyWorkWaiverRequest } from "../api/adrs";
import { renderWithProviders, screen, within } from "../test/render";
import MyWorkWaiverRequests from "./MyWorkWaiverRequests";

/** 2026-11-22 12:00 UTC: the server's snapshot, so "today" is 2026-11-22 whatever the browser's clock says. */
const GENERATED_AT = Date.UTC(2026, 10, 22, 12);

function request(patch: Partial<AdrMyWorkWaiverRequest> = {}): AdrMyWorkWaiverRequest {
  return {
    waiverId: 7,
    adr: { id: 12, key: "ADR-0012", name: "Retain audit logs", status: "ACTIVE" },
    entity: { blueprint: "service", identifier: "billing-api" },
    entityTitle: null,
    requestedById: 5,
    requestedByName: "Ola",
    requestedByDeleted: false,
    requestedAt: GENERATED_AT - 2 * 86_400_000,
    requestedUntil: "2026-12-10",
    ...patch,
  };
}

const rows = () => screen.getAllByRole("listitem");

describe("MyWorkWaiverRequests", () => {
  test("a row names the asset, the ADR, who asked and when, the requested day, and opens that waiver's card", () => {
    renderWithProviders(<MyWorkWaiverRequests items={[request()]} generatedAt={GENERATED_AT} />);
    const [row] = rows();
    expect(within(row).getByRole("link", { name: "billing-api" })).toHaveAttribute("href", "/adrs/12/waivers/7");
    expect(within(row).getByText("billing-api (service)")).toBeInTheDocument();
    expect(within(row).getByText("ADR-0012 · Retain audit logs")).toBeInTheDocument();
    expect(within(row).getByText("Requested by Ola, 2 days ago, until 2026-12-10")).toBeInTheDocument();
    expect(within(row).queryByText("Can only be rejected")).not.toBeInTheDocument();
  });

  test("the requester's title leads when there is one, the identifier and blueprint stay under it", () => {
    renderWithProviders(<MyWorkWaiverRequests items={[request({ entityTitle: "Billing API" })]} generatedAt={GENERATED_AT} />);
    expect(screen.getByRole("link", { name: "Billing API" })).toHaveAttribute("href", "/adrs/12/waivers/7");
    expect(screen.getByText("billing-api (service)")).toBeInTheDocument();
  });

  test("an empty title falls back to the identifier", () => {
    renderWithProviders(<MyWorkWaiverRequests items={[request({ entityTitle: "" })]} generatedAt={GENERATED_AT} />);
    expect(screen.getByRole("link", { name: "billing-api" })).toBeInTheDocument();
  });

  test("a deleted requester is marked the way the history marks one", () => {
    renderWithProviders(<MyWorkWaiverRequests items={[request({ requestedByDeleted: true })]} generatedAt={GENERATED_AT} />);
    expect(screen.getByText("Requested by Ola (deleted account), 2 days ago, until 2026-12-10")).toBeInTheDocument();
  });

  test("a request whose day is before the server's today can only be rejected; today and later cannot", () => {
    renderWithProviders(
      <MyWorkWaiverRequests
        items={[
          request({ waiverId: 1, entity: { blueprint: "service", identifier: "lapsed" }, requestedUntil: "2026-11-21" }),
          request({ waiverId: 2, entity: { blueprint: "service", identifier: "today" }, requestedUntil: "2026-11-22" }),
          request({ waiverId: 3, entity: { blueprint: "service", identifier: "later" }, requestedUntil: "2026-11-23" }),
        ]}
        generatedAt={GENERATED_AT}
      />,
    );
    const [lapsed, today, later] = rows();
    expect(within(lapsed).getByText("Can only be rejected")).toBeInTheDocument();
    expect(within(today).queryByText("Can only be rejected")).not.toBeInTheDocument();
    expect(within(later).queryByText("Can only be rejected")).not.toBeInTheDocument();
  });

  test("the asset's names stay text: markup in them is never interpreted", () => {
    renderWithProviders(<MyWorkWaiverRequests items={[request({ entityTitle: "<b>bold</b>" })]} generatedAt={GENERATED_AT} />);
    expect(screen.getByRole("link", { name: "<b>bold</b>" })).toBeInTheDocument();
    expect(document.querySelector("b")).toBeNull();
  });
});
