/** The ONE place the ADR route family is spelled out — never hand-assemble an ADR URL. */
export const adrsPath = "/adrs";
export const newAdrPath = `${adrsPath}/new`;
export const adrPath = (id: number) => `${adrsPath}/${id}`;
/** Stable fragment for the validity controls on an ADR detail page. */
export const ADR_VALIDITY_ID = "validity";
export const adrValidityPath = (id: number) => `${adrPath(id)}#${ADR_VALIDITY_ID}`;
export const ADR_DISCUSSION_ID = "discussion";
export const ADR_ISSUES_ID = "issues";
export const adrDiscussionPath = (id: number) => `${adrPath(id)}#${ADR_DISCUSSION_ID}`;
/** Stable fragment for the Applies to tab (where the weekly conformance report points). */
export const ADR_APPLIES_TO_ID = "applies-to";
export const adrAppliesToPath = (id: number) => `${adrPath(id)}#${ADR_APPLIES_TO_ID}`;
/** Stable fragment for the waivers section of the Applies to tab (where a waiver notice points). */
export const ADR_WAIVERS_ID = "waivers";
export const adrWaiversPath = (id: number) => `${adrPath(id)}#${ADR_WAIVERS_ID}`;
/** One waiver's card on its ADR (the route that pins it above the waivers list; the URL the pushed set carries to Toadie). */
export const adrWaiverPath = (id: number, waiverId: number) => `${adrPath(id)}/waivers/${waiverId}`;
export const adrIssuesPath = (id: number) => `${adrPath(id)}#${ADR_ISSUES_ID}`;
/** The decision log: the read-only overview of what is in force, what was decided lately, what expires and what waits for a decision. */
export const decisionLogPath = "/decision-log";
