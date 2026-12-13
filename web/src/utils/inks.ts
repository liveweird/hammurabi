// Text in a status hue: the AA-tested ink tokens of `themeVariables.ts`, for a Mantine `c` prop. A hue name (`c="red"`) is the hue's FILLED
// colour, a button fill that fails AA as text on the canvas and in the dark scheme, and a shade-suffixed one (`"orange.8"`) is fixed
// to one scheme; these flip with the scheme and `theme.test.ts` pins their ratios.
export const INK = {
  error: "var(--hammurabi-ink-error)",
  warning: "var(--hammurabi-ink-warning)",
  success: "var(--hammurabi-ink-success)",
  waiting: "var(--hammurabi-ink-waiting)",
} as const;
