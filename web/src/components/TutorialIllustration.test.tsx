import { expect, test } from "vitest";
import { renderWithProviders, screen, within } from "../test/render";
import TutorialIllustration, { type TutorialIllustrationKind } from "./TutorialIllustration";

const examples = [
  ["decisionFlow", /^The ADR lifecycle/, "Solution draft"],
  ["daci", /^Four DACI roles/, "Approver"],
  ["teamDirectory", /^A team directory entry/, "Morgan Lee"],
  ["tagTaxonomy", /^A Scope category/, "Platform"],
  ["accountAccess", /^A user account/, "Role · Administrator"],
  ["featureControl", /^The MFA feature/, "Disabled"],
] satisfies [TutorialIllustrationKind, RegExp, string][];

test.each(examples)("the %s diagram presents its description and example", (kind, name, example) => {
  renderWithProviders(<TutorialIllustration kind={kind} />);
  const figure = screen.getByRole("figure", { name });
  expect(within(figure).getByText(example)).toBeVisible();
});
