import type { ParseKeys } from "i18next";
import type { TutorialIllustrationKind } from "../components/TutorialIllustration";
import { adrsPath, decisionLogPath } from "../utils/adrLinks";
import { myWorkPath } from "../utils/navigation";
import { tagsPath } from "../utils/tagLinks";
import { teamsPath } from "../utils/teamLinks";
import { usersPath } from "../utils/userLinks";

export type TutorialStep = {
  title: ParseKeys;
  body: ParseKeys;
  /** A stable `data-tour` token. Omitted steps are presented in the centre of the page. */
  target?: string;
  illustration?: TutorialIllustrationKind;
};

export const appTour: readonly TutorialStep[] = [
  { title: "tutorials.app.welcome.title", body: "tutorials.app.welcome.body" },
  {
    title: "tutorials.app.navigation.title",
    body: "tutorials.app.navigation.body",
    target: "navigation",
  },
  {
    title: "tutorials.app.decisions.title",
    body: "tutorials.app.decisions.body",
    illustration: "decisionFlow",
  },
  { title: "tutorials.app.search.title", body: "tutorials.app.search.body", target: "search" },
  { title: "tutorials.app.account.title", body: "tutorials.app.account.body", target: "user-menu" },
];

/** Read-only introductions for every leaf in the shared sidebar navigation. */
export const featureTutorials: Readonly<Partial<Record<string, readonly TutorialStep[]>>> = {
  [myWorkPath]: [
    {
      title: "tutorials.features.myWork.overview.title",
      body: "tutorials.features.myWork.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.myWork.roles.title",
      body: "tutorials.features.myWork.roles.body",
      target: "my-work-role",
      illustration: "daci",
    },
    {
      title: "tutorials.features.myWork.sections.title",
      body: "tutorials.features.myWork.sections.body",
    },
  ],
  [decisionLogPath]: [
    {
      title: "tutorials.features.decisionLog.overview.title",
      body: "tutorials.features.decisionLog.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.decisionLog.reading.title",
      body: "tutorials.features.decisionLog.reading.body",
      illustration: "decisionFlow",
    },
    {
      title: "tutorials.features.decisionLog.follow.title",
      body: "tutorials.features.decisionLog.follow.body",
    },
  ],
  [adrsPath]: [
    {
      title: "tutorials.features.adrs.overview.title",
      body: "tutorials.features.adrs.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.adrs.search.title",
      body: "tutorials.features.adrs.search.body",
      target: "adr-search",
    },
    {
      title: "tutorials.features.adrs.filters.title",
      body: "tutorials.features.adrs.filters.body",
      target: "adr-filters",
    },
    {
      title: "tutorials.features.adrs.lifecycle.title",
      body: "tutorials.features.adrs.lifecycle.body",
      illustration: "decisionFlow",
    },
  ],
  [teamsPath]: [
    {
      title: "tutorials.features.teams.overview.title",
      body: "tutorials.features.teams.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.teams.structure.title",
      body: "tutorials.features.teams.structure.body",
      illustration: "teamDirectory",
    },
    {
      title: "tutorials.features.teams.access.title",
      body: "tutorials.features.teams.access.body",
    },
  ],
  [tagsPath]: [
    {
      title: "tutorials.features.tags.overview.title",
      body: "tutorials.features.tags.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.tags.taxonomy.title",
      body: "tutorials.features.tags.taxonomy.body",
      illustration: "tagTaxonomy",
    },
    {
      title: "tutorials.features.tags.retirement.title",
      body: "tutorials.features.tags.retirement.body",
    },
  ],
  [usersPath]: [
    {
      title: "tutorials.features.users.overview.title",
      body: "tutorials.features.users.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.users.access.title",
      body: "tutorials.features.users.access.body",
      illustration: "accountAccess",
    },
    {
      title: "tutorials.features.users.safety.title",
      body: "tutorials.features.users.safety.body",
    },
  ],
  "/feature-flags": [
    {
      title: "tutorials.features.featureFlags.overview.title",
      body: "tutorials.features.featureFlags.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.featureFlags.filters.title",
      body: "tutorials.features.featureFlags.filters.body",
      target: "feature-flag-filters",
    },
    {
      title: "tutorials.features.featureFlags.control.title",
      body: "tutorials.features.featureFlags.control.body",
      illustration: "featureControl",
    },
  ],
};
