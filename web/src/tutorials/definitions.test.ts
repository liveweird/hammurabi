import { describe, expect, test } from "vitest";
import en from "../locales/en/tutorials.json";
import pl from "../locales/pl/tutorials.json";
import { visibleSections } from "../utils/navigation";
import { appTour, featureTutorials, type TutorialStep } from "./definitions";

function navRoutes(): string[] {
  return visibleSections(true)
    .flatMap((section) => section.items)
    .map((leaf) => leaf.to)
    .sort();
}

function hasTranslation(locale: unknown, key: string): boolean {
  const parts = key.replace(/^tutorials\./, "").split(".");
  let value: unknown = locale;
  for (const part of parts) {
    if (value === null || typeof value !== "object" || !(part in value)) return false;
    value = (value as Record<string, unknown>)[part];
  }
  return typeof value === "string" && value.length > 0;
}

function allSteps(): TutorialStep[] {
  return [
    ...appTour,
    ...Object.values(featureTutorials)
      .filter((steps): steps is readonly TutorialStep[] => steps !== undefined)
      .flat(),
  ];
}

describe("tutorial definitions", () => {
  test("every visible sidebar leaf has exactly one feature tutorial", () => {
    expect(Object.keys(featureTutorials).sort()).toEqual(navRoutes());
  });

  test("feature tutorials begin at the page heading and contain useful depth", () => {
    for (const steps of Object.values(featureTutorials)) {
      if (steps === undefined) continue;
      expect(steps.length).toBeGreaterThanOrEqual(2);
      expect(steps.length).toBeLessThanOrEqual(4);
      expect(steps[0]?.target).toBe("page-heading");
    }
  });

  test("the quick tour follows stable shell anchors", () => {
    expect(appTour.map((step) => step.target)).toEqual([
      undefined,
      "navigation",
      undefined,
      "search",
      "user-menu",
    ]);
  });

  test("every referenced title and body exists in English and Polish", () => {
    for (const step of allSteps()) {
      expect(hasTranslation(en, step.title), `missing English key ${step.title}`).toBe(true);
      expect(hasTranslation(en, step.body), `missing English key ${step.body}`).toBe(true);
      expect(hasTranslation(pl, step.title), `missing Polish key ${step.title}`).toBe(true);
      expect(hasTranslation(pl, step.body), `missing Polish key ${step.body}`).toBe(true);
    }
  });
});
