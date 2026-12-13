// Text in a status hue: the AA-tested ink tokens of `themeVariables.ts`, for a Mantine `c` prop. A hue name (`c="red"`) resolves to
// `--mantine-color-<hue>-text`, the hue's FILLED colour in the light scheme (it would follow the filled-button overrides) and its 4-shade
// in the dark one, and a shade-suffixed one (`"orange.8"`) is fixed to one scheme; these tokens flip with the scheme, mean one thing each
// (error, warning, success, waiting) and `theme.test.ts` pins their ratios.
export const INK = {
  error: "var(--hammurabi-ink-error)",
  warning: "var(--hammurabi-ink-warning)",
  success: "var(--hammurabi-ink-success)",
  waiting: "var(--hammurabi-ink-waiting)",
} as const;
