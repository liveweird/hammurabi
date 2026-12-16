# Frontend (`web/`)

Vite + React 19 + TypeScript SPA: the shell + auth, user/feature management, MFA, password reset,
the changelog, the flat-teams registry and the ADMIN telemetry panel — the foundation, trimmed from Flow
(`~/Sources/flow` @ 4e43e480, 1.57.1, the donor: port building blocks from there, don't reinvent; Astrolabe's trim of the same
shell is the precedent) — plus the ADR pages, the Decision log and the personal **My work** landing page. Routes are lazy.

- Dev server: `cd web && npm run dev` (port **5181** — not Vite's 5173 default, so Hammurabi can run
  beside the sibling stacks' 5173–5178 and 5180; the port table is in `.claude/docs/ci.md`). All backend routes live under the
  `/api/` namespace and Vite proxies the single `/api` subtree → `http://localhost:8090`. Any
  other path is served as `index.html` so React Router owns the SPA URL space and browser reloads
  don't collide with API routes.
- Production build: `cd web && npm run build` → static files in `web/dist`. In the Docker image
  these are baked in and served by the Ktor server itself (via `WEB_STATIC_DIR`; see
  `plugins/Routing.kt`), so production is single-origin and there is no Vite proxy — the SPA and
  `/api` share `http://localhost:8090`.
- Regenerate API types: `cd web && npm run gen:api`. Reads
  `server/src/main/resources/openapi/documentation.yaml` directly (no server needed) and writes
  `web/src/api/schema.ts`. Run this after editing the OpenAPI spec; commit the regenerated
  `schema.ts` in the same change.
- **Quality gates (the frontend counterpart of the backend's detekt)**: `npm run lint` carries
  `eslint-plugin-sonarjs` (recommended) plus core size/complexity backstops — zero-findings gate;
  rule tuning lives in `eslint.config.js` ONLY, one commented override per deliberate idiom, and
  any inline `eslint-disable` needs a justifying comment. `npm run lint` runs with `--cache --cache-strategy content`
  (`web/.eslintcache`, gitignored; a warm run is ~0.6 s against ~12 s, CI restores the file between runs); the config is not type-aware, so a per-file cache is sound, and a config change or an
  ESLint/node upgrade re-lints everything on its own. `npm run knip` is the dead-code gate
  (unused files/exports/dependencies; `knip.json` ignores the generated `schema.ts` and the
  `ajv` devDependency pinned only for `@stoplight/spectral-cli`'s resolution) — keep exports that
  only the declaring file uses un-exported, and delete what knip flags rather than ignoring it.
  **The API-contract gate**: `npm run lint:api` Spectral-lints the OpenAPI spec and
  `api-guidelines/examples/conformant.yaml` with `--fail-severity=warn`, through Hammurabi's local ruleset
  `web/spectral.hammurabi.yaml` (it `extends` the shared `api-guidelines/api-guidelines.spectral.yaml`, which is the other
  team's area and never edited; it switches off only the two registered-gap rules `x-sla`/`termsOfService`, each with
  its reason). A finding is fixed in the spec; a new local `off` needs an inapplicability comment, never a fixable finding;
  `npm run check:api` (`scripts/check-api.mjs`) regenerates the API types in memory and diffs
  them against the committed `src/api/schema.ts` — it must never overwrite that file, so
  `gen:api` stays the one command developers run to update it.
- **Build version stamp**: `vite.config.ts` injects `__APP_COMMIT__` (short sha, `+dirty` when the
  worktree has uncommitted changes) and `__APP_COMMIT_TIME__` (commit ISO timestamp) via `define`,
  declared in `src/vite-env.d.ts`. Env vars `GIT_SHA`/`GIT_COMMIT_TIME` override the local-git
  lookup — the Dockerfile's SPA stage sets them explicitly (its worktree never matches the index,
  so the dirty check would false-positive), and CI can do the same when building without `.git`.
  `src/components/VersionStamp.tsx` renders `v<APP_VERSION> · <sha> · <time>` at the bottom of the
  navbar (`App.tsx`) and under the login card (`components/AuthCard.tsx`).

## Layout conventions

- **Flat directories**: `pages/`, `components/`, `hooks/`, `utils/`, `api/`, `changelog/`,
  `locales/{en,pl}/`, `test/` — no deeper nesting, no per-feature folders (a feature contributes
  files into these).
- **Default exports for components/pages**, named exports for everything else; **no path
  aliases** — relative imports only.
- **Co-located tests**: `Foo.test.tsx` sits beside `Foo.tsx`; shared test scaffolding lives in
  `src/test/` (`setup.ts` forces `en`, `render.tsx` is the provider wrapper — it and every
  file-local `MantineProvider` must pass `env="test"`, or Select/Popover interaction silently
  fails under happy-dom; `http.ts` holds the fetch stubs).
- **CSS modules only where the theme can't express it**: styling belongs in `src/theme.ts`
  (Mantine `createTheme` — component `extend`s, defaultProps) with `src/theme.module.css` for the
  class-level parts; a per-component `*.module.css` is the exception, not the pattern. **Before writing a rule, look for it in the theme and in style props**:
  page caps are `maw` with the constants in `utils/layout.ts` (`CONTENT_MAX_WIDTH`, `WIDE_MAX_WIDTH`, `WORKSPACE_MAX_WIDTH`, `FORM_MAX_WIDTH`),
  spacing and sizing are props, and the shared idioms are classes in `theme.module.css` that pages COMPOSE with a template literal:
  `surface` (the card background, on a `Paper withBorder`) and `card` (the same with a hairline frame and the large radius, for a plain
  element), `plainList`, `divided` (a hairline between children), `ruleAbove`, `topAligned` (a table row read from the top),
  `breakWord`/`breakAnywhere`, `scrollTarget` (a heading a link scrolls to clears the sticky header) and `touchTarget` (44px for a coarse pointer).
  A rule two modules both need moves into the theme; never repeat it. Colours are Mantine variables and `themeVariables.ts` tokens, never hex, and
  a status colour reaches an element through a Mantine colour prop (`color`, `c`) fed by the vocabulary maps in `utils/adrStatus.ts`, or, where only a swatch is needed (the decision log's status dot), a `data-hue` attribute matched by one CSS rule per hue in its module (the hue list is pinned by `DecisionLogCounts.test.tsx`), never a hand-built `--mantine-color-${hue}-…` string.
  **The modules that remain, and why** (a new one needs a line here): `components/PageHeader`, `PaginationBar` and `FilterPanel` own the
  styling of a shared component (the title scale and wrapping; the container query that hides the first/last page controls; the panel's toolbar,
  tinted fields area and chevron); `components/AccountForm` (the account forms' responsive padding and hairlines); `components/DecisionLog` (the
  decision log's status grid and three-lane layout, driven by the PAGE's container width, and its row grid); `components/MarkdownRichEditor` (maps
  MDXEditor's own variables onto the tokens) and `components/MarkdownView` (the discussion-body typography); `components/TutorialIllustration`
  (compact grids and connectors that reflow with the tutorial card); `pages/MyWork` (its two-column board
  by container query and the attention-row grid); `pages/Changelog` (the release timeline: version and date in a sticky left column); `pages/AdrWorkspace`
  (the ADR list's row typography, the create form's container-query layout and the detail panes' sizing); `pages/NotificationPreferences` (the Bell/Email
  columns that shrink with the table's container). Tables are NOT in the list: the frame, row hairlines and radius are the theme's `Table.extend`, and
  `WorkspaceTable` only adds the scrolling region and its size container.
- Pages are **lazy** (`React.lazy` in `App.tsx`); new routes register above the `path="*"`
  NotFound catch-all (LAST child, never feature-gated). **The nav model lives in
  `utils/navigation.ts`**, shared by the sidebar and the command palette: `NAV_SECTIONS` —
  labelled, always-open sections (currently Overview: My work, Decision log, ADRs; and Administration: Teams, Tags, Users, Feature flags) of `NavLeaf`s (the
  `label` is a typed i18n key; `adminOnly?` gates admin leaves, `keywords?` adds raw palette search terms for a renamed page's old name, and `visibleSections(isAdmin())`
  drops an emptied section) — plus `ACCOUNT_NAV` (Change password, Notification preferences, Changelog), which the header
  `UserMenu` and the palette render and the sidebar never does. Sections are static captions
  (`role="group"` + `aria-label`), never toggles: every leaf is always in the DOM, so tests and
  e2e address the links directly; leaf clicks close the mobile drawer; `activeNavPath` is the
  longest-prefix matcher over the leaves. **The icon rail (Lettuce's):** a header `ActionIcon`
  beside the Burger (`appShell.toggleNav`, `data-expanded` while expanded) narrows the desktop
  navbar from 240 to 64px — `rail = navCollapsed && !opened`, remembered under
  `hammurabi.viewSettings.appShell.navCollapsed`; in rail mode each leaf is an icon-only `NavLink`
  (`classes.railLink`) whose `aria-label` IS the label (so every by-name locator keeps working)
  inside a right-hand `Tooltip`, section captions become hairline `Divider`s. The mobile overlay
  always shows full labels.
- **The shell header** is 48px: brand, the `CommandPalette` trigger, the notifications bell (`NotificationsButton`, "Notifications (0.6.0)" below), and the `UserMenu` (avatar →
  identity from `GET /users/{id}` under the `["user", id]` key, language, theme as a three-state
  SegmentedControl, Change password, Notification preferences, Changelog with the what's-new badge, for an ADMIN a "Telemetry panel" toggle, Sign out). The version
  stamp stays in the sidebar footer. **`components/CommandPalette.tsx`** wraps
  `@mantine/spotlight` (pinned to the core version — keep every `@mantine/*` on one version) over
  a module-level store (`utils/commandPalette.ts`): the session's pages, plus the "Raise an ADR" action (everyone) and an ADMIN-only show/hide action for the telemetry panel. No
  `highlightQuery` — it splits labels into `<mark>` fragments that role/name locators cannot
  match.
- **Page chrome**: every page is a `Stack gap="md"` on the canvas starting with
  `components/PageHeader.tsx` (`title` → the `order={2}` heading tests locate, `description?`,
  `backTo?`, right-aligned `actions?` — the ONE place a page's primary "New …" button lives — and
  a `toolbar?` row). `PageHeader` sets the shared title scale, wraps actions on narrow layouts and
  titles the browser tab (`hooks/useDocumentTitle.ts`: "{title} · Hammurabi", `documentTitle?` when the tab needs more than the heading, e.g. an ADR's key; `AuthCard` does the same for the sign-in pages).
  No `Container` and no page-wrapping `Paper`; widths come from
  `utils/layout.ts`: full-bleed lists, `Box maw={CONTENT_MAX_WIDTH}` for registry tables and the
  changelog, and `Paper withBorder maw={FORM_MAX_WIDTH}` for the left-aligned field forms.
  The one spinner is `components/LoadingBlock.tsx` (`TableLoadingRow` wraps it);
  `components/EditPageLoadState.tsx` is the edit pages' shared load-failure triage (centered
  loader, else a back-to-list alert); `EmptyState` takes the Tabler icon COMPONENT and sizes it
  itself (an optional `hint` is the next step under the label; `compact` is the same body for a card, a side panel or a drawer: the decision log's sections, the history, a discussion thread) and a sub-collection's pager is `components/CompactPagination.tsx` (icon-only controls named, nothing for one page) while a list's footer is `PaginationBar`. **One heading outline everywhere**: the `PageHeader` title is the h2, a page's cards/sections are h3
  (`<Title order={3} size="h4">` keeps the look), their inner blocks h4; and every `Table` has an accessible
  name (`aria-label` — the words of the heading above it, or a `<area>.tableAria` key).
  Registry and settings tables use `WorkspaceTable` for a native table inside a labelled,
  keyboard-scrollable `ScrollRegion`. Give wide tables a `minWidth` that keeps columns readable.
  Page tests pin the outline with `test/headings.ts`'s `headingOutline()`.

## The typed API layer (`src/api/`)

The OpenAPI spec at `server/src/main/resources/openapi/documentation.yaml` is the contract between
backend and frontend — hand-maintained, not auto-generated from routes. Swagger UI is at
`http://localhost:8090/openapi` (dev). The layer is small hand-written modules:

- **`http.ts`** (transport): `authedFetch()` with the single-flighted silent refresh on a 401. A DEFINITIVE rejection signs the session out, a TRANSIENT failure keeps it — **never collapse the two**; stale requests and refresh completions must not publish credentials, clear a newer login or retry across session identities. `ApiError` (read RFC 7807 fields via the `detail`/`instance`/`type` getters, never hand-cast `err.body`); `jsonRequest<T>()`/`voidRequest()` for every ordinary endpoint wrapper; `buildQuery()` for list wrappers (`false` and `0` ARE sent). Every transport fetch carries `timeoutSignal()` — new `fetch` call sites in `api/` must attach it. Refresh/wrapper internals: `.claude/docs/web-internals.md`.
- **`session.ts`**: token/roles/userId under the `hammurabi.auth.*` localStorage keys (`persistSession`, `persistRefreshedSession`, the `isAdmin()`/`getUserId()` accessors; `getSessionExpiresAt()`/`sessionLimitReached()` for an Okta session's end, outside `SessionSnapshot`; `SessionEndNotice` warns 5 minutes before it, the client clock never ends a session); ADMIN-dependent components use `useAdmin()` from `auth.tsx`. Details: `.claude/docs/web-internals.md`.
- **Session boundary** (`components/SessionBoundary.tsx` + `utils/sessionQueryCache.ts`): binds the root `QueryClient` to logical session identity — a different sign-in, sign-out or cross-tab change must synchronously remove caller-scoped query data before the next account renders, a token rotation within one identity must retain it, and late requests from the previous identity must not repopulate the new account's UI or cache. Keep this at the session boundary rather than clearing individual page keys. Mechanics: `.claude/docs/web-internals.md`.
- **`auth.ts`**: login, the MFA exchange and the Okta hand-off exchange, `loginOptions()`, self-service password reset, and logout (`logout()` is
  best-effort — local credentials are cleared immediately, before awaiting the revoke POST for the
  captured token pair; a delayed completion never clears a later login, and the function never
  throws).
- The types come from the generated `schema.ts`; a new endpoint's wrapper goes into its feature's
  module (a new feature area gets a new module — never a catch-all file). Avoid heavyweight client
  generators (Orval/Kiota) — the lightweight pairing of `openapi-typescript` (types only) +
  hand-written fetch is intentional.

Explicit sign-out opens `/login` without a saved return destination (a self password change signs out the same way, with its own notice: `flagSignedOut("passwordChanged")`; a definitively rejected refresh past an Okta session's stored end flags `"sessionLimitReached"`); anonymous access to a protected link preserves its path. Reading the signed-out notice during render must be side-effect free (acknowledge it after the login page commits). Test logout navigation with the real route guards from a protected detail or list page. Details: `.claude/docs/web-internals.md`.

**Okta sign-in (1.9.0).** The login page asks `GET /login/options` (`loginOptions()`, `["loginOptions"]`) and shows "Sign in with {label}" and an "or" divider only when `sso` is non-null; the label is plain text (the server caps it at 50 characters) and a failed load leaves password sign-in alone, silently. The button is a TOP-LEVEL navigation to `/api/v1/login/sso/start` (`startSsoLogin`: never fetch or XHR); the server's start takes no parameter, so the return path (same-origin, re-validated on the way in and out) is kept for the tab in sessionStorage `hammurabi.sso.returnTo` and, when an attempt fails, moved into the login page's router state as `from` (so a password sign-in and an Okta retry both honour it) and cleared from storage. The cancelled and not-allowed messages name the options label (a neutral "single sign-on" before it is known), never a hard-coded vendor. The server's callback redirects to `/login/sso#code=...`: `pages/SsoCallback.tsx` (route `/login/sso`, OUTSIDE `RedirectIfAuthed`) removes the fragment with `history.replaceState` BEFORE the exchange request, exchanges once (StrictMode-safe, no automatic retry; a signed-in browser is sent home without exchanging), and then `window.location.replace`s `signInDestination({ from: saved path })` (`/` is My work). A 400, 401 or 404 on the exchange is the dead-link message, any other status the `auth.loginFailedStatus` one, a network failure alone the connection text. `exchangeSsoCode` is an anonymous plain `fetch` like `login`, never `authedFetch`, so its uniform 401 never triggers the refresh-and-retry path. A failure returns as `/login#sso_error=<code>`: only the four constants `cancelled`, `expired`, `failed`, `not_allowed` map to a message (`auth.ssoError.*`); any other value is ignored and no fragment text is ever rendered; the fragment is removed from the address bar.

**The Okta identity panel (1.9.0).** `components/UserSsoIdentityPanel.tsx` sits under the user form on `pages/EditUser.tsx`: hidden while `["loginOptions"]` says Okta is off and the account holds no identity, reading the identity under `["userSsoIdentity", id]` (`hooks/useSsoQueries.ts`, shared with the login page), showing the reason instead of a form for an ADMIN or email-MFA account, an assigned identity showing the server's `inactiveReasons` (Active/Inactive badge, one sentence per reason with a generic fallback for an unknown one, the "kept" note; never re-deriving eligibility; Remove in every state; `useUserSsoIdentity` has `gcTime: 0`, the answer depends on role/MFA other pages change), mapping the three typed 409s of the assignment (`utils/userSsoErrors.ts`) and invalidating what a 409 proves stale; the subject is trimmed and checked against the server's rule, assigning waits while the user form is dirty, and removal is confirmed in `ConfirmActionModal`, whose optional `error` prop keeps a failed action's message inside the modal.

`openapi-typescript` is installed with `--legacy-peer-deps` because its declared peer is TS `^5`
while the scaffold uses TS 6; the generated output is compatible. If you re-`npm install` from
scratch, use `npm install --legacy-peer-deps`.

## Error handling

- **ErrorBoundary** (`components/ErrorBoundary.tsx`): a page render crash must never white-screen
  the app. `RouteErrorBoundary` wraps the `<Outlet />` inside `AppShell.Main` (header/nav survive;
  keyed by `location.pathname`, so navigating anywhere recovers), and a plain `ErrorBoundary` in
  `main.tsx` is the last resort for shell crashes. Don't add per-page boundaries — the two mounts
  are the model (the one exception is the conformance panel, whose input is Toadie's data: "Applies to").
- **Catch-all 404**: `pages/NotFound.tsx` is the LAST `path="*"` child of the Shell route. New
  routes go above it.
- **Chunk-load recovery**: `main.tsx` listens for `vite:preloadError` (a redeploy 404s the old
  hashed chunks) and reloads once, rate-limited via sessionStorage (`hammurabi.chunkReloadedAt`, max
  one reload/minute) so a genuinely missing chunk falls through to the ErrorBoundary instead of
  looping.
- **Query retry policy**: the `QueryClient` in `main.tsx` uses `shouldRetryQuery` (`api/http.ts`)
  — NEVER retry a 4xx (the answer won't change; retrying only delays the error UI), at most two
  retries for transient failures.
- **Messages**: never render `error.message` (it's the internal `API <status>` / the browser's
  "Failed to fetch") — map statuses to i18n keys via the shared mappers in `utils/saveError.ts`:
  `saveErrorMessage(err, t, keys)` for mutations (per-status keys + a `failed` fallback) and
  `loadErrorMessage(err, t)` for list loads. Errors render inline as `color="red" variant="light"`
  Alerts — never as toasts. A failed QUERY renders through `components/ErrorAlert.tsx`
  (`error`, optional `title`), never an inline `<Alert>{loadErrorMessage(…)}</Alert>`; a form/action failure
  (an already-mapped string) renders through `components/FormErrorAlert.tsx`, never a hand-written red `<Alert>`.
- The `@mantine/notifications` host is mounted in `main.tsx` (top-center, autoClose 2500, limit 3
  — deliberately not in App, so unit tests never mount it). **Success toasts only, with fixed
  vocabulary only** (`showSuccessToast(t("<area>.toast.*"))` in `utils/toast.tsx` — teal, never
  user-entered values; errors stay inline).

## Shared list-page building blocks (the Users.tsx template)

Every list page composes the same ported Lettuce blocks — copy `pages/Users.tsx`, don't re-derive:

- **State**: filters in `useStoredState` (persisted under
  `hammurabi.viewSettings.<viewKey>.filter.*`, text filters debounced 300 ms — the DEBOUNCED value
  goes into the query key, and any action reading the filters reads the DEBOUNCED value too, so a
  click never operates on a slice the table isn't showing), sort/page/pageSize from
  `usePagedSort(initialSort, filterDeps, { key, sortFields })` with `SORT_FIELDS ... as const`.
  Every query derived from one area keys under that area's prefix (`["users", …]`, `["teams", …]`),
  so refreshing an area prefix after a mutation refreshes all its active queries and invalidates
  inactive cached data.
- **Query**: `useQuery({ queryKey: ["<area>", page, pageSize, sortParam, ...filters], queryFn: list<Area>(...), placeholderData: keepPreviousData })`.
- **Chrome**: `FilterPanel` (collapsed by default, persisted, active-count badge) +
  `ClearableTextInput` for freetext filters (debounced); `SortHeader` renders its OWN `Table.Th`
  (so the sort state lands as `aria-sort` on the header cell — don't wrap it in another Th);
  `TableLoadingRow` (`isLoading && !data`) / rows / `EmptyState` (`!isError`) triage in the tbody;
  a `color="red" variant="light"` Alert with `loadErrorMessage` ABOVE the table on error;
  `PaginationBar` below.
- **The colour vocabulary is app-wide, not per-page**: the lapis `hammurabi` brand = the interactive accent only (primary CTA,
  active nav item, focus); red = hard/blocking (validation errors, destructive confirm buttons, a failed row, a violated
  constraint); orange = warning / waived (a soft finding, drift); gray = neutral state; cyan = in progress; grape = waiting;
  teal = success (success toasts and notices) — never stock blue, indigo or violet for a status, which sit beside the lapis. A new status colour goes through that vocabulary, not a page-local pick. The lapis has one deliberate use beyond CTAs, nav and focus: the lifecycle diagram's two interactive meanings - the heavy outline of where this ADR is, and the heavier arrows of the moves the caller may make now ("The ADR pages").
- **Delete**: `useDeleteConfirm` + `ConfirmDeleteModal` — the hook owns modal state and the
  success toast, the page owns cache refresh. For mutations while a list remains mounted, use
  `refreshQueriesAfterMutation(queryClient, ["area"], ...)` from `utils/queryRefresh.ts` after
  success. It cancels all affected query groups before invalidating them: a newly keyed initial
  fetch has no cached data even when `keepPreviousData` displays rows, so default invalidation
  alone may reuse a pre-mutation response. Keep refresh out of failed mutation paths.
  **`ConfirmActionModal`** is the non-destructive sibling (Lettuce's, ported with the
  feature-flags bulk actions) — a message plus a neutral cancel and a confirm button whose
  `loading` blocks cancel/close while the action runs; labels arrive already translated.
- **An entity's NAME is the way into its detail page** — a `RouterLink` `Anchor` with an
  interpolated accessible name (`common.action.editAria` = "Edit {{name}}", or an area-specific
  `openAria`), which is what tests and e2e locate. A real link, not an onClick: cmd/middle-click
  opens a tab and it takes keyboard focus. Route families are spelled out ONCE in
  `utils/<area>Links.ts` — never hand-assemble a URL.
- Row action buttons carry interpolated aria-labels (`<area>.editAria` etc.) — unit tests and e2e
  locate by them; table tests query cells by **text**, not `cell` role names. **Row actions**: a
  row with more than two actions bundles them under `components/RowActionsMenu.tsx` — an
  icon-only kebab whose accessible name is `common.table.operationsAria` ("Operations for
  {{name}}"; items are plain `menuitem`s, only one row's menu is open at a time); a per-row
  `Switch` (Feature flags) is state, not an action.

## The ADR pages (0.2.0, discussion 0.3.0)

`pages/Adrs.tsx` (`/adrs`, the primary nav entry), `pages/CreateAdr.tsx` (`/adrs/new`) and `pages/AdrDetails.tsx` (`/adrs/:id`); routes in `utils/adrLinks.ts`, wrappers in `api/adrs.ts`, copy in `locales/*/adrs.json`.

- **My work.** `pages/MyWork.tsx` is the signed-in landing page at `/my-work`. The root URL redirects to it. The sidebar, command palette and default sign-in destination use `myWorkPath`. The role filter is `participantRole` in the URL and the caller-scoped query `['adrs', 'my-work', role]` (`keepPreviousData`: changing the role never blanks the page - the previous rows stay, dimmed and `aria-busy`, with the role they were fetched for, which is what their "view all" link uses - and the polite live region announces the new result, the role and each section's count, once it is in). The reason badge colours are `MY_WORK_REASON_COLOR` in `utils/adrStatus.ts` (escalation red, expiring and returned orange, stalled drafts and reviews gray, a review waiting for YOUR decision grape), and the reason wording is an exhaustive switch over the schema's reasons. The server classifies attention, supplies recent history and sorts the open ADRs. **Waiver requests (1.8.0):** inside "Needs your action", a subsection "Waiver requests waiting for your decision" (`components/MyWorkWaiverRequests.tsx`, the response's `waiverRequests` section, an Approver's queue: oldest first, the server's 12 with its own "more" line) is drawn only when it has rows, and the section's empty state only when BOTH lists are empty. A row is identity only: the asset (the requester's title if there is one, else its identifier; the identifier and blueprint under it), the ADR key and name, the requester (a deleted account marked as the history marks it, `adrs.history.deletedAccount`) with how long ago and the day asked for, and one router link to `adrWaiverPath(adrId, waiverId)` (that waiver's card pinned on its ADR); a request whose day is before the snapshot's UTC day (`generatedAt`, never the browser clock) wears an orange "Can only be rejected" badge. The asset's names are text nodes; `relativeTime` lives in `utils/relativeTime.ts`. The live region counts the queue like the other sections. The page links to the full filtered ADR list and uses `#validity`, `#discussion` or `#issues` to open the relevant detail section. Discussion links select the corresponding tab and focus its heading.
- **Decision log.** `pages/DecisionLog.tsx` reads `["adrs", "overview"]` once. The responsive status grid links each count to the ADR list and uses the shared status colors. The activity panel groups Awaiting decision, Expiring soon and Recently decided. Awaiting decision highlights the caller's reviews and links their Approver queue. Expiring soon uses the response's UTC day (`generatedAt`) for overdue dates. In force groups active ADRs by category and tag, with a separate Untagged group. Each row is one link with the ADR key and name. Use `adrListPath(patch)` for filtered list links and keep a visible "+N more" label with a screen-reader suffix that identifies its destination.

- **Applies to (1.4.0).** A fifth tab in `AdrMainPane` (`components/AdrAppliesTo.tsx`, imported statically; the tab state is the page's, `"appliesTo"`; `#applies-to`, `ADR_APPLIES_TO_ID`, opens it and focuses its heading). It exists when `adr.conformanceEnabled` (the `emailAvailable` precedent) or the ADR holds a `scopeQuery` (`hasAppliesToTab`); otherwise there is no tab and nothing is fetched. **Enabled:** `AdrEnforcementView` (read-only, every status: the scope in a monospace `Code block`, the mode and its parameters, `complyBy`, the overrides table with each override's parameters; manual instructions are plain text), **Edit** for whoever `canEditEnforcement` says (the server's verdict, never re-derived) opening `AdrEnforcementEditor` (one form over `utils/enforcementForm.ts`, one `PUT /adrs/{id}/enforcement` under the revision captured when it opened, the ADR snapshot it opened on, the per-asset overrides edited in `AdrOverridesEditor` (1.7.0: a row per override over the shared `ModeFields` of `AdrEnforcementFields`, a count against the 200, Remove, and two ways in that share ONE gate, `addOverride`: the typed blueprint + identifier, checked by `utils/entityGrammar.ts` (the client mirror of the server's `EntityGrammar.kt`; UTF-16 lengths, `.`/`..` refused), and "Add override" on a row of the scope preview's sample, whose button is named by `aria-labelledby` (its own words + the row's identifier and blueprint cells), never an i18n template, since the names are Toadie's text; the override rows follow the same rule: a row is keyed by `entityKey` (blueprint + NUL + identifier, lower-cased) and named "identifier (blueprint)" by its own text nodes through `aria-labelledby` (the Remove button, the mode control), so `a/b`+`c` and `a`+`b/c` never read alike; an asset listed already, in any case, or a 201st is refused in words; Enter in the typed fields adds and never submits the form; the server's bounds are mirrored in `utils/enforcementForm.ts`, instructions are SENT exactly as typed or stored (the server keeps a first line's indentation, so an untouched one must round-trip) and only COUNTED and blank-checked in the server's form, `sanitizedInstructions`; the limits in the copy are interpolated from `ENFORCEMENT_LIMITS` with the `number` format); an ACTIVE ADR adds the amendment notice and a required one-line `reason`, and its scope cannot be emptied; failures are `AdrWriteError kind="enforcement"`, the server's 400 being untyped so one fixed sentence names the possible causes) with `AdrScopePreview` under the scope field (it does not ask for the stored scope when the form opens: it runs after the first edit, debounced, or on "Check scope"; Retry on failure; only a short polite status is announced), and `AdrConformancePanel` (Toadie's summary as a counts table, and under it `AdrConformanceRecords`, 1.5.0: the assets worst first, which is Toadie's own order (no client sort), 10 a page (`CompactPagination`, which takes `disabled`), a status and a team filter (`Select`s; the team options are the summary's `byTeam` names of 1 to 200 characters on one line, each once) and a review column (`AdrConformanceReviewCell`: the verdict through the `verdictView` Map with a gray fallback, the reporter as a text node and the time in the reader's zone, and the due text of `reviewDue`, ported from Toadie, which follows the record's STATUS, never the browser clock: `STALE` is "overdue" whatever the date says and any other status reads "due"; the panel adds a one-line Stale legend chosen by the MODES the rule uses, its own plus its overrides' (`enforcementModes`, passed down as `modes` by `AdrAppliesTo`; `staleLegendKey`): only MANUAL "Stale: the review is overdue", only AUTOMATED "Stale: the newest result is older than the freshness window", both one sentence that says either, none no legend (never the rows of the page shown: the legend explains the whole rule's count); an AUTOMATED record's cell adds `resultFresh`'s line, "Fresh until <when>" or, for `STALE`, an orange "Result out of date since <when>" (`freshUntil` is an instant, in the reader's zone), and an `ERROR` verdict is an orange "Check error" badge); the records query `["conformance", id, "records", page, status, team]` is enabled only once the summary has answered and is not being asked again, and its filters and pager are inert while a page is fetching (`aria-disabled`, `readOnly` and changes ignored, never the native `disabled`, so a keyboard user keeps focus; a polite live region then announces "N assets, page X of Y"), because the server allows ONE call to Toadie in flight per user and a second is `toadie-busy`, which is why the Retry of a failed page does nothing while the summary is being asked again, a page past the end (rows missing under a positive total) moves to the last page, the records' own crash fallback has a "Refresh the list" that drops the cached pages and remounts the list, and a transition, a saved enforcement and a reload refresh the summary ONLY (`invalidateConformanceSummary`, never the `["conformance", id]` prefix) and the records follow the new summary (the filters and page reset whenever the summary re-answers, because the subtree is keyed by its `dataUpdatedAt`; that reset is what keeps the records in step with it); a busy or silent Toadie reads as it does for the summary through `ConformanceLoadAlert`, and the list has its own error boundary inside the panel's; links only when the server sent them (see the trust-domain item below); `pushed: false` says "not sent yet" ("being sent" for a decision in force), and every transition or Reload marks it stale; **the panel's Refresh is always visible** (1.7.0, beside the heading: it asks for the summary again and the records follow; it rests with `aria-disabled`, still focusable, while a page of records is on its way, for the one-call-in-flight rule); the typed 503 shows the server's own fixed sentence as its own line plus **Retry**; `toadie-busy` has its own message; fetches only with a scope). **Disabled with a stored scope:** only the scope, **Remove scope** and the ADR's own waivers ("Waivers (1.7.0)" below; no call to Toadie) (one PUT with a null scope, for those who may edit; a decision in force keeps its scope, so it gets the sentence instead). **The Approver sees it before approving:** while IN_REVIEW with a scope, `AdrStatusControl` shows `AdrReviewScopeNotice` (an orange notice above the buttons with the WHOLE scope in a bounded, scrollable, focusable monospace block so a long query cannot hide a clause, the mode, the override count when there are any and a link that opens the tab) to a caller whose `allowedTransitions` offers ACTIVE. History: `ENFORCEMENT_CHANGED` lists what changed (scope and instructions by name, the short fields with their sides), `SCOPE_AMENDED` its reason.
- **Waivers (1.7.0).** The last section of the Applies to tab (`components/AdrWaivers.tsx`, shown whenever the ADR holds a scope, **integration on or off**: the server lets a waiver be withdrawn, rejected or revoked in every state and the list is our own data, so the verdict buttons stay reachable on a switched-off deployment while a request stays `canRequestWaiver`, which the server keeps false there; its `Title order={4}` is `id={ADR_WAIVERS_ID}` (`"waivers"`, exported by `utils/adrLinks.ts`), `tabIndex={-1}`, `scrollTarget`, drawn at once, before the list answers, so a link can focus it). Wrappers `api/waivers.ts`; the list is `["adrs", "waivers", id, "list", page, state]` (10 a page, newest first, one optional `state` filter) and the linked one `["adrs", "waivers", id, "one", waiverId]`, both under the `["adrs"]` prefix so every waiver write refreshes them with the history. **Every button follows the row's server verdicts** (`canApprove`, `canReject`, `canRevoke`, `canExtend`, `canDelete`: `AdrWaiverCard`, named "<action> <identifier> (<blueprint>)" by `aria-labelledby` over the card's own name node, since the asset's names are the requester's text) and **whether an approval is in force is the server's `inForce`** ("Not in force" on an `APPROVED` row that is not), never the browser clock; the asset is drawn first (monospace identifier and blueprint), the requester's title dimmed under it, the reason, the requester, the last decision and its note as text nodes. States are `WaiverStateBadge` (`WAIVER_STATE_COLOR`: requested grape, approved teal, revoked orange, rejected and expired gray). **Asking:** `AdrWaiverRequestModal` from a **Request waiver** action on a row of the conformance records (shown only when the ADR's `canRequestWaiver` says so, in its own column, and not on an `EXEMPT` row: that list is the rule's real scope, so the asset is given and never edited; `AdrConformanceRecordRow`), or from **Request a waiver** in the section with a typed blueprint and identifier (a waiver may be asked for an asset not in scope yet; `utils/entityGrammar.ts`, the title optional). The form mirrors the server (`utils/waivers.ts`: the reason ONE line (a `TextInput`, so no line break can be typed) of 1 to 2,000 UTF-16 units with no control, hidden direction or bidirectional-mark character, the day a real day that is today (UTC) or later, the title at most 200) and tells the requester that an approved reason is sent to Toadie and shown to its users. **Deciding:** `AdrWaiverDecisionModal` for Approve (a last exempt day from today up to the earlier of the requested day and the ADR's `expiresOn`, defaulting to that day, and an optional note of at most 2,000, SENT as typed and counted as the server counts it, `noteLength`) and Reject or Revoke (the note only); **Withdraw request** confirms first. **Extending (1.8.0):** an **Extend** button on `canExtend` (the Approver or an ADMIN, never their own request unless ADMIN; the server's verdict, never the browser's) opens the same dialog as a fourth decision, `"EXTENDED"` (`extendWaiver`, `PUT .../waivers/{waiverId}/until` `{until, note?}`; no revision header): a new last exempt day from the day after the current one (`extensionBounds`, `utils/waivers.ts`) up to the ADR's `expiresOn` or `9999-12-31`, the requested day being NO bound, opening on the current last day plus 30 days clamped to that latest day (`extensionDefaultDay`: a month is the usual grant, and the clamp keeps the default valid) and an optional note of at most 2,000 that is THIS extension's, replacing an earlier extension's (the hint says so); `dayRules` in the modal picks the approval's or the extension's bounds, a 400 on `until` beside the day names that range (`extendRefused`), and the typed 409s are the same notices (`waiver-settled`: it is no longer in force, the words say "decided, withdrew or ended"). The card shows "Extended by <name> on <date>" (a deleted extender marked like a deleted decider) when `extendedAt` is set and the extension's note in its own box titled "Extension note by <name>", apart from the approval's note, which stays under the approver; the toast is "Waiver extended" and the refresh is the approval's. **Failures:** a 400 the mirror missed is shown beside the field the server's message names (`waiverProblemField` only CHOOSES the field, and only a field the dialog DRAWS counts: a request from a row has no blueprint, identifier or title input, a decision no `until` without an approval; the words are ours), every other one, a refusal of an undrawn field included, as `AdrWriteError kind="waiver"` (a refusal is never swallowed): the typed 409s `waiver-closed`, `waiver-duplicate`, `waiver-request-limit` (the requester's 20 pending requests on the ADR: its own words, never the in-force cap sentence) and `waiver-settled` each in words in the orange notice with the reload button (titled "This request cannot be made now" on a request, "This cannot be done now" for `closed`/`duplicate`/`request-limit` and "This waiver has moved on" for `settled` elsewhere; the dialog stays, and on a REQUEST Reload keeps it open with what was typed, on a decision it closes), the typed 409s `waiver-in-force-limit` and `waiver-set-too-large` (`inForceLimit`, `setTooLarge`: a red refusal, no reload) each as "revoke one first", 403, 404 and the generic 429 in fixed words. There is no revision header: the server's move map guards a decision. **`#waivers`** (the bell's and the email's link) is mapped by `AdrDetails` to the Applies to tab and focuses the heading; without that tab (no scope, no integration) `AdrMainPane` shows the Document tab, silently, and a scope on a switched-off deployment still has the section to focus. **The route `adrs/:id/waivers/:waiverId`** is the link the pushed set carries (Toadie shows it beside an exempt asset): the same page, on the same section, with that waiver fetched on its own and pinned above the list as "The waiver you opened" (full verdicts; it stays in the list too when its page is the one shown, because dropping it would make the pager's server `total` disagree with the cards); a waiver that is gone, withdrawn, not a number or above the int32 range is one short gray notice, "This waiver no longer exists", never an error page. **An exempt row** (the records table, `AdrConformanceRecordRow`) draws "Exempt until <day>" in its Waiver cell, a router link to `adrWaiverPath(adrId, waiverId)` (`/adrs/:id/waivers/:waiverId`, `utils/adrLinks.ts`: that card pinned), from the record's `waiver` object when `recordWaiver` (`utils/conformance.ts`) passes it (`until` through `isValidIsoDate`, `waiverId` a whole number 1 to 2^31-1; anything else draws nothing, and only those two members are read, never Toadie's `url`, which is never an `href`); the day is a text node of its own and the link is named by `aria-labelledby` over the words, the day and the asset's identifier and blueprint nodes. The Waiver column shows when the caller may request a waiver (`canRequestWaiver`) OR a row of the page has a drawable waiver.
- **Toadie's data is another trust domain (the C4 audit; `utils/conformance.ts`).** Every Toadie string (a diagnostic's `message`/`suggestion`, a team, an entity's blueprint/identifier/title, a scope-health token) is a React TEXT NODE: no `dangerouslySetInnerHTML`, no `MarkdownView`, never inside an i18n template or `<Trans>` (`i18n.ts` turns escaping off). A status, mode, verdict, scope health and diagnostic code are OPEN strings: a `Map` lookup with a neutral gray fallback (`statusView`, `healthView`, `diagnosticLabel`), never a switch or an index into an object. Counts (`formatCount`), positions (`position`), times (`safeToadieTime`: `Date` range or null), lengths (`clampText`), row numbers and a team's per-status keys (the seven known plus one Other sum) are clamped before they are drawn; the preview result has its own boundary too. The `waiver` object of a record is never rendered, spread or merged: `recordWaiver` reads its `waiverId` and `until` members alone, validated, and draws the day as a text node and the id as a route of ours (our own waivers, the section above, are Hammurabi's data). Links are the one exception, through ONE gate, `webLink` (`utils/conformance.ts`): http(s) only, the RAW text must start with `http://` or `https://` and a host (no `javascript:`, `data:`, `https:foo`, `https:///host`, leading space), no whitespace, control character or backslash anywhere, ASCII only, no userinfo, a host of at most 253 characters with labels of at most 63 (the server's rules); it returns a BRANDED `WebLink` (the normalised `href` and its host) or null, and `ConformanceLink` accepts only that type and draws the anchor (`target="_blank" rel="noopener noreferrer"`, a visually hidden "opens in a new tab") from that result only. Three links exist: a result's `evidenceUrl` in the review cell (labelled "Evidence (host)": the host is what a reader judges it by; the server sends it only for a host in the operator's `TOADIE_EVIDENCE_HOSTS`, otherwise just `evidenceHost`, drawn as plain text "Evidence: host" with no anchor), a record's `entityUrl` on its asset name and the summary's `ruleUrl` at the head of the panel, the last two built by the SERVER from its own `TOADIE_BROWSER_URL` (absent when that is unset; hosts are labelled from their END by `hostLabel`, never `clampText`, in a wrapping cell; the SPA never assembles a Toadie URL and never reads one from an answer's other fields). The conformance queries (`["conformance", id]`, `["scopePreview", query]`) sit OUTSIDE the `["adrs"]` prefix so an ADR write never re-asks Toadie, with `retry: false`, `staleTime` of a minute and no refetch on focus or reconnect; the preview is debounced 700 ms and never asked for an empty query (it shares the 20-a-minute `scope-check` budget with the review gate and the PUT). `AdrConformancePanel` has its own `ErrorBoundary`: the one deliberate per-surface boundary, because its input is not ours. `api/conformance.ts` holds the typed readers (`previewAdrScope`, `getAdrConformance`, `listAdrConformanceRecords`); `replaceAdrEnforcement` is in `api/adrs.ts`. Two typed problems tell Toadie's trouble from ours: `toadie-unavailable` (503, no answer; `toadieUnavailableDetail` is the server's own fixed sentence, shown as a separate line: the rejected key, the lost rule) and `toadie-busy` (429, Toadie's limit, the server's cap on calls to it, a busy slot or the scope-check budget). `adrWriteError` shows `adrs.error.conformanceBusy` for `toadie-busy` ONLY (`isToadieBusy`); our own `adr-write`/`conformance` 429s stay the generic "wait a minute". Copy: `locales/*/conformance.json`.
- **Export (0.8.0).** `components/AdrExportButton.tsx` (a `data-print="hide"` action; the failure is an inline red `role="alert"` line, `utils/adrExport.ts`) sits in both pages' `PageHeader` actions: **Export Markdown** on the detail page (everyone who can read the ADR) calls `exportAdr(id)`, **Export (ZIP)** on the list calls `exportAdrs(filters)` with the SAME `filters` object the list query uses (no paging or sort; disabled while a date range is inverted; the server's `400` over 500 matches reads "narrow the filters"). The download goes through `api/download.ts` (`downloadRequest`: `authedFetch`, so the bearer token and the silent refresh apply, the body as a Blob, the file name from `Content-Disposition` accepted only when it is a plain slug) and `utils/saveFile.ts` (an object URL on a throwaway `<a download>`); page tests mock `../utils/saveFile`.

- **The list** is the Users/Teams table (`RegistryListTable`, `usePagedSort` with a descending initial direction: newest first) with its FILTERS in the URL
  (`hooks/useAdrListParams.ts` over `utils/adrListParams.ts`), written by `replace`; page, page size and sort stay `usePagedSort`'s.
- **Find (0.5.0).** The URL keys ARE the list endpoint's parameter names: `q` (name or key), `text` (full text), repeated `status`/`tag`, `createdFrom`/`createdTo`/`updatedFrom`/`updatedTo`/`expiresBefore` (`YYYY-MM-DD`, native `<input type=date>`), `hasOpenIssues`/`hasPredecessor`/`hasSuccessor` (`true`|`false`, absent = any), `participantRole`, and `mine=1` (the signed-in user's own `participantId`; a bare `participantId=<id>` only arrives with another user's shared lens and shows as a removable chip). **1.0.0 renamed four keys** (`participant`, `role`, `supersedes`, `supersededBy` -> `participantId`, `participantRole`, `hasPredecessor`, `hasSuccessor`): the old ones are still READ (a 0.9.x bookmark filters; `LEGACY_KEYS` in `utils/adrListParams.ts`, the current spelling wins), never written, and the first write of the filters drops them. Any filter change resets the page. The **Search** box sits above the Filters panel (outside the badge count): it follows every keystroke, commits the trimmed term to `text` 300 ms later and only when empty or 2+ characters (a lone character shows a hint; a hand-edited one is read as no search). While `text` is set the request carries no sort until a column is picked (the server ranks by relevance; the headers read unsorted and a hint says so), and the page size is capped at 20 in the request and the size control (`SEARCH_MAX_PAGE_SIZE`). An inverted date range is flagged on the field and not requested. A row with `match` renders the name and, under it, the snippet through `AdrMatchText`: the server's plain-text segments as React text, hits in Mantine's yellow `Mark` (never `dangerouslySetInnerHTML`); the link's `aria-label` stays the plain name. The typed 429s (`search-timeout`, `search-busy`) are `loadErrorMessage` sentences ("narrow it" / "try again"), inline like any load failure.
- **Lenses (0.5.0).** `components/LensPicker.tsx` (Toadie's, ported) sits in the Filters panel header: a grouped combo of "My lenses" (`mine=true`) and "Shared lenses" (`mine=false`, creator named) over `hooks/useLenses.ts` (`["lenses", "mine"|"shared"]`, page size 100), plus a **Lens actions** menu. A lens is the `AdrFilterDocument` (the list's parameter names; `utils/lensFilters.ts` maps it to and from the URL filters): applying REPLACES every filter (what the lens lacks is cleared; sort and page size are not part of a lens; its `participantId` equal to the signed-in user is `mine`), saving stores the current URL filters, and the lens the filters equal is highlighted (a picked one they have left reads "Modified"). Save-as, rename/visibility (`LensEditorModal`, one whole-lens PUT that keeps the stored filters), overwrite with the current filters, and delete (`ConfirmDeleteModal`) are each gated by the lens's own `canEdit` / `canDelete`; failures speak through `utils/lensErrors.ts` (403, 404, 409 = name taken or 50 lenses).
- **The detail page**: the main pane is the five Markdown sections (`AdrContentSections`, user Markdown in the `message` variant so its headings never reshape the outline) or the inline editor (`AdrEditForm`,
  `MarkdownField`, the visual Markdown editor: "The Markdown field" below); the side panel is Status (`AdrStatusControl`: one button per `allowedTransitions`; `moveOf(from, to)` names the two moves a target alone cannot - "Send back to draft" (`IN_REVIEW` → `SOLUTION_DRAFT`) and "Withdraw decision" (`ACTIVE` → `WITHDRAWN`); cancelling, withdrawing and sending back confirm in `AdrTransitionModal` with an optional reason of at most 1,000 code points, no control or hidden direction characters (`hasForbiddenReasonCharacter` mirrors `sanitizeMultiLine`; the button stays off), that the History shows as a "Reason:" line; a `400` to a confirmed move can only be the reason, so the dialog stays open with the reason and says it was refused; the bell says "sent back to draft" for the `SENT_BACK` detail), DACI
  (`AdrParticipantsPanel`/`Editor` over `UserDirectorySelect` and `UserMultiPicker`; the Approver picker is disabled when `canChangeApprover` is false and never offers the caller unless an ADMIN: nobody else makes themselves Approver), Tags and Successor (below), Validity, Details (key and timestamps) and History (`AdrHistory` over the ported
  `EventTimeline`; `utils/adrEvents.ts` renders every event type and its params as localized text). All sections are h3 under the page's h2.
- **Validity.** The Validity section follows Status. Expiring-soon rows and expiry reminders link to it through `adrValidityPath`. The server's `canEditExpiry` controls both date actions. When a decision is active and dated, **Extend validity** uses the revision and date shown at opening and accepts a later date. **Edit** can set, change or clear the date. Saving refreshes the ADR, history, overview and filtered list. The Lifecycle tab shows the dated automatic expiry rule when it applies.
- **The discussion (0.3.0)**: the detail page's main pane is `components/AdrMainPane.tsx`, four tabs (a fifth, Applies to, below) - Document (the sections or their editor), Discussion (comments and questions), Issues (issues and escalations) and Lifecycle (below) - each panel is mounted when first opened and then kept, and the
  Discussion/Issues tabs carry the ADR's `unansweredQuestionCount` / `openIssueCount` as badges (so a tab's accessible name reads "Issues open: 2"). Each tab is `AdrDiscussion` (`variant` `discussion` | `issues`, kinds from
  `utils/adrDiscussion.ts`): an oldest-first thread of `DiscussionEntryCard`s (kind and state badges, author, date, `MarkdownView` body in the `message` variant, the tombstone placeholder of a deleted entry, the resolution note; Edit
  inline through `DiscussionEntryEditor`, Delete behind `ConfirmActionModal`, answer / resolve / reopen - resolving asks for an optional note in `DiscussionResolveModal`) and a `DiscussionComposer` (a kind switch, `MarkdownField`, one
  submit named for the kind). The server's `canComment` / `canRaiseIssue` controls posting. If the window closes with a draft open,
  the composer keeps it available with submission disabled. Every action is gated by the entry's own server verdicts (`canEdit`, `canDelete`,
  `canChangeState`; the state change has no window, so an old issue can still be resolved). Wrappers: `api/adrDiscussion.ts` (the entry's `state` and the list's `state` filter, named `status` until 0.9.x; the person fields are flat `authorId`/`authorName`/`authorDeleted` and `stateChangedById`/`stateChangedByName`/`stateChangedByDeleted`; the badge is `DiscussionStateBadge`); query keys `["adrs", "discussion", id, variant, page, onlyOpen]`, so every write refreshing `["adrs"]` also refreshes the counts, the list column and the history. The typed 409 `discussion-closed`
  renders through `AdrWriteError` (`kind="discussion"`) as the orange reload notice. Kind colours (`DISCUSSION_KIND_COLOR`): escalation red, issue orange, question grape, comment gray; settled states teal. The list has an Open issues column (an orange badge).
- **Unsaved ADR drafts.** The authenticated shell's `components/DraftGuardProvider.tsx` (Lettuce's `useBlocker` confirmation at shell scope, so several mounted drafts share ONE blocker, plus a `ConfirmActionModal` "Discard unsaved changes?") confirms leaving a dirty create, document, expiry or discussion form. A form joins with `hooks/useDraftGuard.ts`'s `useDraftGuard(dirty)`: `markSaved()` releases it once the write has landed (before the success navigation, so the blocker lets it through) and `requestDiscard(discard)` is the explicit-cancel path (it asks only when dirty; inside an open Mantine `Modal` the question stacks above it, as `DiscussionResolveModal` does). `hooks/useBeforeUnloadGuard.ts` (Flow's, ported) arms the browser's own unload prompt only while the registry holds a draft. Discussion paging and filtering protect entry drafts. See `.claude/docs/web-internals.md` for the shared router blocker and unload guard.
- **The lifecycle diagram (1.1.0).** The **Lifecycle** tab (`AdrMainPane`, lazy like the others, the tab state is the page's and is not in the URL) draws the workflow: `components/AdrLifecycleDiagram.tsx` (geometry as data, every word from `adrs.lifecycle.*` and the existing `adrs.status.*` / `adrs.transition.*` / `adrs.role.*`) over `components/LifecycleDiagram.tsx` (Lettuce's shared SVG primitive, ported and extended: an edge is a line or any SVG `d` path, two-line captions, `emphasised` edges, a node colour tint, a `minWidth` inside the focusable `ScrollRegion` so a phone scrolls the picture sideways instead of shrinking its type; `data-node` / `data-edge` / `data-current` / `data-emphasised` are the test and e2e hooks). The moves and who takes them are `utils/adrLifecycle.ts` (`ADR_LIFECYCLE_MOVES`, a hand-kept description of the server's machine: its vitest checks the table's internal consistency and the server suite's `AdrLifecycleMirrorTest` parses the literal and pins its edges to `ALLOWED_TRANSITIONS` (the automatic ones to `SYSTEM_STATUSES`) and each actor to what `allowedTransitions` gives a Driver and an Approver - keep the one-object-per-line literal shape; the server still judges every move). Layout: the draft pipeline down the middle, CANCELLED and WITHDRAWN on the right fed by orthogonal buses, the automatic endings (EXPIRED, SUPERSEDED) below ACTIVE, the skip arc and the send back on the left. Each node is tinted with its `ADR_STATUS_COLOR`; terminal nodes other than the current one dim; **where the ADR is = the heavy accent outline + bold**, **the moves the caller may make now = the accent, heavier arrows** (`allowedTransitions` of the ADR response, never re-derived), and under the picture the same facts as text (`Moves from <status>`: each move, who takes it, "You can do this now") because the SVG is one `role="img"` to assistive technology.
- **Tags and successors (0.4.0).** Tags are neutral pills (`AdrTagPills`: gray light badges, never a status colour and never blue, indigo or violet; a RETIRED tag - the registry dropped it - is an outlined, struck-through pill whose accessible name says "retired") on the list (a Tags column) and in the side panel's Tags section (`AdrTagsPanel`; whoever `canEditTags` says gets
  `AdrTagsEditor`: a searchable `MultiSelect` GROUPED by registry category over `useTagCategories`, `["tagCategories"]`, one `PUT .../tags` under the held revision; it starts from the live tags only and says retired ones are dropped on save, since the server refuses a write that keeps one). The list's tag filter is the same grouped picker, written into the URL (repeated `tag`). The Successor section (`AdrSuccessorPanel`) shows both ends of the link
  as links with their status badges; whoever `canEditSuccessor` says gets `SearchPicker` over the list endpoint ("This ADR supersedes…", by key or name, only ACTIVE or pre-active ADRs, never itself) plus **Link**, and **Remove the link** once linked; its picker is `lazy` (no search until the dropdown opens or the user types) and capped at the server's 100-character term; a 409 (a loop, a rival) is `AdrWriteError` `kind="supersedes"` in words. `AdrSupersededBanner` tops the page: orange "This ADR is superseded" with a link once `SUPERSEDED`, a cyan "A successor is on its way" while the successor is only linked AND this ADR is still `ACTIVE` or pre-active (a cancelled, withdrawn or expired ADR shows nothing, and since 1.2.0 the server no longer serves it a `supersededBy` either); whoever `canDetachSuccessor` says (the PREDECESSOR's Driver, Approver, ADMIN) gets **Detach** in it, behind a confirmation, one header-less `DELETE .../successor` (`AdrWriteError` `kind="detach"`).
  The ADMIN registry page is `pages/Tags.tsx` (`/tags`, nav entry and route ADMIN-only; Toadie's Tags page without the entity kinds): one unpaged table of categories with tag pills, `TagCategoryEditorModal` (name, description, a `TagsInput` that folds each tag to its normal form as it is added), a confirmed delete that says ADRs keep the tags as retired.
- **Successor acceptance (1.0.0).** `AdrSupersededBanner` reads a pending successor as a PROPOSAL (grape "A successor is proposed") until `supersededByAccepted`, with **Accept** (a confirmation, `acceptAdrSuccessor`) for whoever `canAcceptSuccessor` says, then cyan "on its way"; `AdrSuccessorPanel` tells under "This ADR supersedes" whether the predecessor's Approver accepted (teal / grape / gray; nothing once the predecessor ended, whose orange "no longer in force" note stands alone, an acceptance it gave while in force included), `AdrStatusControl` shows a waiting hint beside the "missing" one when the move to ACTIVE would be refused, and the typed `successor-not-accepted` 409 is `adrConflict` "successorNotAccepted" (`adrWriteError` kind `accept` has its own 404 and 409).
- **What the user may do comes from the server's verdicts** (`allowedTransitions`, `canEditContent`, `canEditExpiry`, `canManageParticipants`); the Edit button follows `canEditContent` and the expiry editor `canEditExpiry` (the Approver's or ADMIN's
  once the ADR is `ACTIVE`), so the SPA derives no role verdict (`utils/adrAccess.ts` keeps only `missingForReview`). The server re-judges every write.
- **Revision-protected writes send the revision the user acted on.** Open document, expiry, participant and tag editors retain their initial revision. A lifecycle confirmation retains the move and revision shown when it opens. Discussion writes use the entry revision, and successor detach sends the successor ID captured with the confirmation. A refetch can advance the page while an action is open, so the captured revision or ID lets the server refuse the stale action. ADR writes refresh the `["adrs"]` prefix, all through `hooks/useAdrWrite.ts` (the mutation, then settle local state, the refresh, the conformance-summary mark, the success toast, the closing step; the toast words and what closes are parameters, the failure stays an `AdrWriteError` read from the returned mutation; a new ADR write uses it, never a hand-rolled `useMutation` + `refreshQueriesAfterMutation` + `showSuccessToast`). The same holds for the Tags page: the category object captured when its editor or delete confirmation opened carries the `revision` the PUT/DELETE sends. A typed 409 (`revision-conflict`,
  `adr-frozen`, `illegal-transition`; `utils/adrErrors.ts`) renders through `AdrWriteError` as an orange notice with a reload button; every other failure is a red alert in fixed words.
- **One status colour map** (`utils/adrStatus.ts`: gray, grape, cyan, teal, orange, red) feeds `AdrStatusBadge` everywhere (and `MY_WORK_REASON_COLOR` beside it feeds My work's reason badges); a new status colour goes through the vocabulary above.

## The Markdown field

Every user-written Markdown text (the five ADR sections, a discussion entry and its edit) is edited in `components/MarkdownField.tsx`: a **visual (WYSIWYG) editor by default** and a **Markdown source** view (a plain Textarea) behind a Visual/Markdown `SegmentedControl` whose choice is remembered (`hammurabi.viewSettings.markdownField.mode`). The value is ALWAYS the Markdown string; the saved text is shown by `MarkdownView` (the editor's job is to write what that renders). The visual editor is Lettuce's MDXEditor wrapper, ported: `components/MarkdownRichEditor.tsx` (+ `MarkdownCodeBlock.tsx`, `MarkdownRichEditor.module.css`) over `@mdxeditor/editor` (Lexical), **lazy-loaded** (`React.lazy` + `Suspense` with `LoadingBlock`) and split into its own `MarkdownRichEditor` + `lexical` chunks (`vite.config.ts`), so no page pays for it until a field mounts. Rules a change must keep (mechanics: `.claude/docs/web-internals.md` "The Markdown field"):

- **An unchanged field saves its original text.** MDXEditor re-serialises what it loads, and the server records an "Edited" history event per changed field, so `onChange` is emitted only for a USER's edit: never for the editor's own initial normalisation, never before the field was touched, never when the text equals what the parent holds. A new `value` from outside re-mounts the editor. `MarkdownRichEditor.test.tsx` runs the REAL editor (happy-dom) over every construct `MarkdownView` renders and asserts nothing is emitted. **The first real edit does rewrite the whole field in the editor's style** (it renders the same, the History says "Edited"): `*`/`+` bullets to `-`, `***` rules to `---`, loose lists to tight, `1)` to `1.`, setext headings to ATX, indented code to fenced, `<url>` and bare URLs to `[url](url)`, a hard break to a backslash and a newline, `<3` to `\<3`, runs of blank lines collapsed. Hard breaks are kept as hard breaks (`hardBreakPlugin`); anything the editor cannot represent never gets here (it opens as source).
- **Nothing is dropped, nothing is raw HTML.** HTML processing is off (`suppressHtmlProcessing`) and underline/sub/superscript are not offered; raw HTML, reference links, images and anything else the editor cannot represent fail to parse, and the field opens in the Markdown source view with a note (the stored preference is untouched). The text is never rewritten by opening it.
- **The editable region is the field's textbox**: Lexical's `role="textbox"` div carries `aria-labelledby` (the label), `aria-multiline`, `aria-required`, `aria-invalid` and `aria-describedby` (set from outside by a MutationObserver), so `getByRole("textbox", { name: /^Context/ })` finds it in either view. Playwright `fill()` works on it (it inserts text verbatim; the Markdown shortcuts, e.g. `**bold**` becoming bold, fire only for typed keys: `click()` + `pressSequentially()`).
- **`maxLength` never cuts the text**: the counter (`charCountDescription`) shows near the limit and the form's own validation reports a too-long text.
- **Light/dark and brand**: MDXEditor's `dark-theme` class follows `useComputedColorScheme`; its accent variables are mapped onto the lapis tuple and Mantine tokens in `MarkdownRichEditor.module.css`. The editor's own tooltips and dialogs speak the UI language (`locales/*/markdownEditor.json`, passed as MDXEditor's `translation`; a language switch re-mounts it).
- **Tests of anything that merely uses a `MarkdownField`** install the stand-in: `vi.mock("../components/MarkdownRichEditor", () => import("../test/markdownRichEditorStub"))` (a plain textarea with the same name and state), then `await screen.findByRole("textbox", ...)` (the editor is lazy).

## Notifications (0.6.0)

Adder's bell, ported without its live channel, rooms and threads: **there is no push, the bell polls.** `components/NotificationsButton.tsx` sits in the shell header between the palette trigger and the `UserMenu`: a labelled `ActionIcon` ("Notifications (N unseen)", "Notifications (999+ unseen)" once the server's capped `total` reaches `NOTIFICATION_TOTAL_CAP` = 1000) with a brand-accent count `Indicator` (the same lapis as the account menu's what's-new dot: red is blocking, never "unread") and a right-hand `Drawer` that lists the caller's notices newest first, 20 a page (`components/CompactPagination.tsx`, the sub-collection pager the discussion threads and the history share), read only while it is open. The count is `hooks/useUnseenNotifications.ts`: `GET /notifications?seen=false&page=1&pageSize=1`, only `total` read, `refetchInterval` 60 s (not in a background tab), enabled only with a token. Every key sits under the `["notifications"]` prefix (`utils/notificationKeys.ts`), so a write refreshes badge and list together via `refreshQueriesAfterMutation`; the session boundary needs nothing extra (`queryClient.clear()` on an identity change drops them, and the bell closes its drawer and stops reading when the token goes). A row is a `RouterLink` to the ADR (`adrPath`, or `adrValidityPath` for an expiry reminder, `adrAppliesToPath` for the weekly conformance report: the `#applies-to` fragment opens that tab; `adrWaiversPath` for a waiver request, outcome or expiry reminder: `#waivers`, the waivers section of that tab) with a lapis unseen dot plus a visually hidden "Unseen"; a plain click marks it seen (fire-and-forget POST, re-read on settle) and closes the drawer, a modifier-click opens a new tab and changes nothing but the seen mark. "Mark all as seen" shows while anything is unseen. **The sentences** live in `locales/*/notifications.json` (`notifications.event.*`) and are chosen by `utils/notificationText.ts` (`describeNotification`): one per type, the actor's name or "the system" (null actor), the ADR key in the sentence and the ADR name + date/time in the subline; the role, status and entry-kind WORDS come from `adrs.role.*`, `adrs.status.*` and `adrs.discussion.kind.*` and are never copied (the PL sentences put them after a colon or in quotes, since the locale holds only the nominative); an unknown type shows its raw name and an unknown detail shows as sent. The report's sentence ("ADR-0042: 9 non-compliant, 6 overdue") parses `detail` as strictly as the server's email (`<n>,<n>`, ASCII digits, at most nine each); anything else gets the number-free sentence. The waiver sentences name no person ("ADR-0042: a waiver was requested", "ADR-0042: your waiver request was approved until 2027-06-30"): `WAIVER_DECIDED`'s `detail` is `APPROVED,<day>`, `REJECTED`, `REVOKED`, `EXPIRED,<day>` or, since 1.8.0, `EXTENDED,<day>` ("ADR-0042: your waiver was extended until 2027-09-30"; an ISO day, parsed as strictly as the email does), and anything else reads "ADR-0042: your waiver request was decided". The expiry reminder (`WAIVER_EXPIRY_REMINDER`, 1.8.0, sent to the requester a few days before the waiver's last day) reads "ADR-0042: your waiver ends on 2027-06-30" (PL "Twoje zwolnienie kończy się 2027-06-30"): its `detail` is that day, parsed as strictly as the email does (an anchored ASCII `YYYY-MM-DD`; anything else, a null included, reads "ADR-0042: your waiver ends soon"). **Preferences:** `pages/NotificationPreferences.tsx` (`/notification-preferences`, lazy; the `UserMenu` item and the palette entry via `ACCOUNT_NAV`) is one table of every notice kind (seventeen today; the weekly conformance report's row shows only while the GET's `conformanceAvailable` is true and the `WAIVER_REQUESTED` and `WAIVER_EXPIRY_REMINDER` rows only while `waiversAvailable` is true, i.e. the Toadie integration is on; `WAIVER_DECIDED` is always shown, since rejecting, revoking and the expiry pass need no integration; a hidden row is still sent back) with a Bell and an Email `Switch` per row (`aria-label`s "Bell: <kind>" / "Email: <kind>"); Save PUTs every kind the GET listed, `{type, inApp, email}` each (the GET's own shape); email needs the bell (a row whose bell is off has its email switch off and disabled), every email switch is disabled with a gray note when `emailAvailable` is false, and a kind this build does not know is hidden but sent back with its read switches (the email choice of a bell-off row is stored as it was). Wrappers: `api/notifications.ts`.

## Registries (the Teams.tsx template)

The small ADMIN-curated registries (Teams and, since 0.4.0, the tag categories on `/tags`) compose
`useRegistryListControls` for their persisted name filter, debounce and paged sort, and
`RegistryListTable` for the common load/error/empty/pagination states. Each page owns its query
key and parameters, extra filters, columns, row actions and mutation refresh prefixes. Their
editors (e.g. `components/TeamEditorModal.tsx`) share the `RegistryMetadataFields` (name +
description, with `utils/charCount.tsx`'s "123 / 4000" counter) and `RegistryEditorActions`
(save-error alert + cancel/submit footer) components; form rules
(`utils/formRules.ts`'s shared `nameRule`/`descriptionRule`), submit/conflict handling and any
parent/target fields stay local. Keep each registry's field limits explicit and mirrored from the
server's own validation (`infra/validation/Text.kt`'s `requireNameAndDescription`).

**Searchable pickers** (Astrolabe's via Adder, ported): `components/SearchPicker.tsx` owns the search-box mechanics (a debounced server-side term, the caller holds the pick so its label survives later searches); thin wrappers own the query and the texts — `UserDirectorySelect` (`GET /users/directory`, open to every signed-in user; the server REQUIRES a term, so the picker searches only from two characters, page size 20, and shows a hint below that — `minTermLength`/`minTermHint`). `TeamManagerSelect` stays on the ADMIN-only users list. The DACI pickers (Driver, Approver, Contributors) are `UserDirectorySelect`s; a team picker joins as a wrapper when an ADR needs one.

## Forms (the CreateUser/EditUser template)

- Shared vocabulary in `utils/<area>Form.ts`: the `<Area>FormValues` type, length constants
  mirroring the server's, a `<area>FormValidation(t)` factory (rules identical to the server's —
  keep them in sync), and `toRequest`/`fromResponse` mappers. The field block lives in
  `components/<Area>FormFields.tsx`; the pages own submit/error/navigation.
- Edit prefills via **`form.initialize(...)` guarded by `!form.initialized` during render** —
  never a `useEffect`. Submit is a plain async fn with local `submitting`/`error` state wrapped by
  `form.onSubmit`; success → `invalidateQueries` (list + detail) → `showSuccessToast` →
  `navigate(list, { replace: true })`; failure → `saveErrorMessage` into an inline Alert.
- **Layout**: `AccountForm.module.css` sets responsive padding and separates settings and actions
  with hairlines. Keep the field form left-aligned under `PageHeader` and use `backTo` for its list.

## User management and feature flags

Passwords are generated client-side and revealed exactly once (`components/OneTimePasswordModal.tsx` sets `closeOnClickOutside={false} closeOnEscape={false}`; closing drops the plaintext for good). The management routes sit under ONE `<Route element={<RequireAdmin />}>` in `App.tsx` — no page redirects itself, their queries stay `enabled: isAdmin()`; UX only, the server's `requireAdmin` is the rule. Users live under `/users` (list, `/new`, `/:id/edit`, `/:id/features`; `utils/userLinks.ts` spells the family out — never hand-assemble a URL); feature flags (`/users/:id/features`, ADMIN `/feature-flags`): mind the wholesale-replace semantics — a PUT whose disabled set omits `MFA` ENABLES it. Page narratives (`pages/Users|CreateUser|EditUser|ChangePassword|FeatureFlags|UserFeatures.tsx`): `.claude/docs/web-internals.md`.

## Per-feature rules (every page)

The ADMIN telemetry panel (`components/Telemetry*.tsx`, the shell's right-hand aside: memory, storage, requests, JVM) is the only chart surface. Rules that apply to every page:

- **Charts** (any page): charts live only in lazy chunks, each chart component imports `@mantine/charts/styles.css` itself, a legend for two or more series, one axis (never dual), every chart has its numbers in a table beside it, colour is never the only carrier of identity, and colours come from the existing vocabulary in `utils/chartColors.ts` (no new hue for meaningful series; series keyed by arbitrary names — statuses, columns, people — draw from its `CATEGORY_PALETTE`; every mark clears WCAG 1.4.11, ≥ 3:1). Tests mock `@mantine/charts`. 
- **Dates** render deterministically (`YYYY-MM-DD` / `YYYY-MM-DD HH:mm` via `utils/formatDate.ts`), never `toLocaleString()`. **A timestamp is read in its reader's zone**: every ADR-page timestamp (updated, history, discussion, notices) passes `browserTimeZone()` as the `timeZone` of `formatDate`/`formatDateTime` (UTC is only the default); a date-only value (`expiresOn`, the `YYYY-MM-DD` filters) is a calendar day and is never shifted, and the telemetry panel stays UTC (the server's sampling clock). Tests that print a timestamp pin the zone through `test/timeZone.ts`.
- **Failures render inline, never as a toast** (see "Error handling"); success toasts use the fixed vocabulary only.

## Guided tutorials

The question mark to the left of Search opens the current sidebar page's tutorial. On other
pages it opens the library, which is also available from the account menu. The library lists the
quick app tour and guides grouped by the sections visible to the signed-in user. Selecting a
guide opens its landing page. Use Back and Next to move through a guide. Done completes it,
and Abandon or Escape closes it. The quick app tour can also pause. Resume it from the header
or the library on the same page. Guides use example data in their diagrams.

The authenticated `TutorialProvider` shares the sidebar's navigation model. Add a guide in
`src/tutorials/definitions.ts` for each sidebar destination and keep both locale bundles in sync.
The lazy `TutorialRunner` uses stable `data-tour` anchors on existing shell and page controls.
It waits for a lazy destination's heading and centers steps when the target is offscreen or
unavailable. On phones the quick tour reveals the navigation. A launch from another page still
goes through the unsaved draft guard. The [browser journey](../e2e/scenarios/tutorials.md)
covers the launchers, mobile layout, read-only walkthroughs and translated diagrams.

See the [tutorial library](../.claude/docs/images/tutorial-library.png) and the
[ADR lifecycle walkthrough](../.claude/docs/images/adr-lifecycle-guide.png) for examples.

## Internationalization (i18n)

The SPA is **N-language by architecture** via react-i18next (`src/i18n.ts`); the shipped bundles
are English (THE default and fallback everywhere) and Polish. All user-facing strings go through
`const { t } = useTranslation()` / `<Trans>` — **no hardcoded UI text**. Conventions:

- **Resources** live in `src/locales/{en,pl}/<area>.json`, one file per area (`adrs`, `appShell`, `auth`,
  `changelog`, `common`, `conformance`, `decisionLog`, `lenses`, `markdownEditor` (the visual editor's own tooltips and dialogs), `myWork`, `notifications`, `tags`, `teams`, `telemetry`, `tutorials`, `users`); `i18n.ts` merges them into a single
  `translation` namespace, so keys read `area.key` (e.g. `t("auth.signIn")`). Only EN is
  statically imported — its typed `en` tree is the key canon AND the runtime fallback; every other
  language is auto-discovered from `locales/<lang>/` via `import.meta.glob`. Bundles are eager on
  purpose; move non-EN to lazy loading when a 3rd language ships or a bundle grows large.
- **Keys are typed**: `src/i18next.d.ts` augments i18next's `CustomTypeOptions` with `typeof en`
  from `i18n.ts` (the `@public`-tagged export — knip can't trace the d.ts consumer), so every
  `t()` call and `i18nKey` is compile-checked against the EN tree — a typo or removed key fails
  `tsc`/`npm run build`. Fields holding a key are typed `ParseKeys` (from `i18next`), never
  `string` (the `NavLeaf` `label` pattern in `utils/navigation.ts`); functions taking a translator
  take `TFunction`, never a hand-written `(key: string) => string`.
- **`common.*` is the shared source**: actions, field labels, shared vocabulary. Reuse it instead
  of duplicating; build Mantine `Select` option labels from `t()` at render so they translate.
- **Keep key parity vs EN for every shipped language** — a shipped bundle is all-or-nothing: every
  English key must exist in each `locales/<lang>/` (language-specific plural variants are
  expected), enforced by `locales/parity.test.ts` (auto-discovers language folders; also pins
  folders == `SUPPORTED_LANGUAGES`). Use i18next interpolation (`{{name}}`) and plural keys rather
  than string concatenation.
- **Adding a language** = a complete `locales/<lang>/` folder (parity-gated) + one code in `SUPPORTED_LANGUAGES` (`i18n.ts`) + one `NATIVE_LANGUAGE_NAMES` line; the server-side steps are in `.claude/docs/web-internals.md`.
- **Polish voice convention** (inherited from Lettuce): inclusive slash forms, active/direct
  voice, same tense and meaning as the English; spell out irregular feminines in full. No
  impersonal/passive dodges.
- The language switcher is the Language section of `components/UserMenu.tsx`; the user language is ONE synced property (the switcher also saves it server-side — it drives every email). Details: `.claude/docs/web-internals.md`.
- **Tests render English**: `src/test/setup.ts` imports `../i18n` and forces `en`, so text-based
  assertions match the EN resources.

## Theming

**The design language is theme-owned** (Lettuce's "clean enterprise SaaS" posture) —
`src/theme.ts` + `src/themeVariables.ts` + `src/theme.module.css` are the single source, and
`src/theme.test.ts` guards every contrast ratio:

- The brand is the 10-stop **`hammurabi` lapis lazuli indigo tuple** (`#eef1fb #dce2f6 #b8c3ec #93a4e2 #7d90de #5a70d2 #4459c8 #3a4cb0 #2f3f94 #263378`,
  hue ≈ 228°) with `primaryShade: { light: 7, dark: 8 }` — the shades that carry white text sit at its deep end (white on shade 7 and on shade 8
  clear 4.5:1, pinned in `theme.test.ts`) — and `autoContrast: true`.
  **Restrained** — in UI chrome and status badges (chart series colours are
  `utils/chartColors.ts`'s): lapis marks only primary CTAs, the active nav item (a light tint + a
  3px accent bar), focus and the lifecycle diagram's "you are here" / "moves you can make now" marks — it is the interactive accent and nothing else (see the colour vocabulary). Everything else
  is neutral BY THEME DEFAULT — `Anchor` is text-coloured with a
  hover underline, `Chip` is `variant="light"`, `Badge` is `variant="light" color="gray"` (a colourless badge is neutral, never the brand), `ActionIcon` is
  `variant="subtle" color="gray"` (destructive ones pass `color="red"`), `Menu` is bottom-end in a
  portal, tables are `verticalSpacing="xs"` (≈40px rows). Pages never pass those props back. Teal
  is the SUCCESS colour, red the BLOCKING one, orange the warning one (soft findings, waived); the ADMIN role badge is
  `variant="outline" color="gray"`. **Never use stock blue, indigo or violet for a status** (in progress is cyan) — they sit next to the lapis brand. The light
  canvas carries a faint lapis cast (`#f4f5fa`), pinned equal to `index.css`'s first-paint hex.
- **Colour tokens are AA-tested** (`themeVariables.ts`: `LIGHT_TOKENS`/`DARK_TOKENS`/`LIGHT_VARIANT_INKS`, wired in through `cssVariablesResolver` in `main.tsx`). Never hand a shade-suffixed colour (`"orange.8"`) to a light Badge/Alert — the tint comes from the hue, the ink from that map. **Hue-coloured text is an ink token** (`utils/inks.ts`: `c={INK.error}`), not `c="red"` (it follows the hue's filled colour in light) or `c="orange.8"`; **a filled button's fill** comes from the theme (`LIGHT_FILLED`/`DARK_FILLED` darken the hues whose stock fill fails 4.5:1 under its label — red, orange, teal, cyan, blue), so a page never overrides one; `theme.test.ts` checks every hue under Mantine's real label rule (picked from the 7-shade in both schemes). Internals (`--hammurabi-accent-ink`, the first-paint hexes): `.claude/docs/web-internals.md`.
- `theme.module.css` is scheme-aware **via `light-dark()`** throughout (tables card-framed on a
  quiet tinted canvas, white header/navbar surfaces, hairline borders) — new surface styling
  follows that pattern, not `[data-mantine-color-scheme]` selectors. Every `Table` inherits the
  card frame + hoverable rows + neutral compact header from the theme's `Table.extend` — don't add
  per-table frames. The row hairline is always on (the theme's `.table` draws it; never toggle `withRowBorders`), and the frame rounds every thead/tbody combination (header only, rows only, both).
- Soft diffuse `shadows` scale; tightened heading sizes (pages title themselves with `order={2}`).
- Inter is bundled (`@fontsource-variable/inter`, imported in `main.tsx`) so it loads same-origin
  and satisfies the CSP `font-src 'self'`; the system stack is the fallback.
- **Overlay accessibility rules (pinned by the e2e axe sweep over dialogs):** every `Modal` and
  `Drawer` passes `closeButtonProps={{ "aria-label": t("common.action.close") }}` — Mantine's
  close X has no default name — or hides the X with `withCloseButton={false}` when a footer
  button is the one deliberate exit (`OneTimePasswordModal`).
- **A scroller that can overflow is a focusable, labelled region.** A table wider than its box or
  capped by `maxHeight` goes in `components/ScrollRegion.tsx` (native scroller, `tabIndex={0}`,
  `role="region"`, the table's own i18n name as `aria-label`, the `tableScroll` focus ring) — never a
  bare `Table.ScrollContainer`; axe's `scrollable-region-focusable` fails any that overflows without it.
- The logo SVGs are computed geometry — change them in a vector editor, never by hand-editing the path data; restyle rule: keep aria-labels, roles and real semantic elements stable. Details: `.claude/docs/web-internals.md`.

## Changelog & app versioning

The user-facing changelog is a **build-time artifact** — no DB, no API, changes only with a
deploy. `src/changelog/entries.ts` holds `ChangelogEntry` rows (`version`, `date` `YYYY-MM-DD`,
`en`/`pl` **markdown** bodies), newest first; the app's only human-readable version is
`APP_VERSION` in **`src/changelog/version.ts`** — its own tiny module so the shell's eager imports
(VersionStamp, the what's-new dot) never pull the bilingual entries into the main bundle (the
entries ride the lazy Changelog chunk only). **A release = the new entry at the top of
entries.ts + the bump of that one literal** (the Gradle `1.0.0-SNAPSHOT` is unrelated);
`entries.test.ts` pins `CHANGELOG[0].version === APP_VERSION`, so forgetting either half fails the
suite. Release convention:

- Write both language bodies by hand (or LLM) — never derive them from commit messages. Bodies
  are *content*, so they live in the data file, not `locales/`; the PL body follows the Polish
  voice conventions (inclusive slash forms, active voice).
- Keep dates descending (same-day releases are fine — newest stays on top), versions unique, and
  both bodies non-empty — pinned by `src/changelog/entries.test.ts`.
- Complete publication with the annotated version tag and bilingual GitHub release described in
  [the application release process](../.claude/docs/app-releases.md). A version is a roadmap
  milestone: its release commit bumps the version with its one entry (a later fix is folded in before the tag, or ships as a patch).
  Documentation/test-only changes keep the version; published tags never move.
- Keep phrases that tests assert on in plain text runs: markdown formatting splits text nodes,
  and testing-library's `getByText` matches direct text nodes only.

Rendering & UI wiring (details: `.claude/docs/web-internals.md`): `pages/Changelog.tsx` renders the entries through `MarkdownView` and calls `markChangelogSeen()`; bodies are authored EN+PL only, by policy. The "what's new" dot is driven by `hooks/useChangelogSeen.ts` via `useSyncExternalStore` — do **not** replace that with a plain localStorage read in state.

## Not yet ported from Toadie / Lettuce (port, don't reinvent)

When a feature needs a Lettuce or Covenant `web/` building block (`safeBackParam`, `StatusPill`/`MetaStrip`/`FormFooter`/`ListToolbar`, the catalog filter-set/facets, the CodeMirror editor), port the sibling's `web/` implementation and its `web/CLAUDE.md` section wholesale — the list is in `.claude/docs/web-internals.md`. (`hooks/useRovingGrid.ts`, kept as prior art, was deleted in the 1.0.0 checkup, C-SMELL-1: no grid view consumed it; Flow's implementation is the donor.)
