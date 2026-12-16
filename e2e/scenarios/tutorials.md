# Guided tutorials

- **Spec**: [tests/tutorials.spec.ts](../tests/tutorials.spec.ts)
- **Actors**: the seed administrator (`admin@hammurabi.local`)
- **Owns** (exclusive server-side state): nothing — read-only

## Scenario: tutorials explain every navigation section without changing workspace data

1. The administrator signs in at phone width and opens **Tutorials** from the account menu.
   - *Expected*: Help, Search and the account control fit in that order at 320 px. The accessible
     library lists **Quick app tour** and all seven permitted sidebar guides under **Overview** and
     **Administration**, and has no WCAG A/AA violations in the light or dark scheme.
2. They start **Quick app tour**, move to its navigation stop and choose **Pause**.
   - *Expected*: the walkthrough reports its progress, opens the mobile navigation for its
     navigation stop, closes while remembering step two and returns focus to the account launcher.
     The header icon and the library entry both read **Resume app tour**.
3. They resume from the header, go Back, then walk through to Done.
   - *Expected*: the walkthrough reopens on step two, Back reaches step one, completion closes it,
     and the original URL never changes.
4. At desktop width they choose **Tags** from the tutorial library.
   - *Expected*: the app navigates to Tags, waits for the lazy page to render and then runs its
     multi-step guide through Done.
5. They open ADRs and use the question mark to the left of Search, labelled **How this page works**.
   - *Expected*: the feature guide starts at step one with its primary action focused and offers no
     Pause. They advance to step two and choose **Abandon**, which closes it and restores focus.
     Replaying starts at step one. Escape abandons it with the same focus result, and another replay
     starts at step one before reaching a named illustration with no WCAG A/AA violations in either scheme.
6. They switch only the browser's saved locale to Polish and replay the ADR guide.
   - *Expected*: progress and controls read in Polish, and the illustration has a distinct localized
     accessible name. The launcher regains focus on exit.
7. They restore English, open Changelog and use the question mark, now labelled **Tutorials**, then press Escape.
   - *Expected*: it opens the tutorial library and regains focus when the library closes.
8. The journey records API traffic after sign-in.
   - *Expected*: walkthroughs make no non-GET API requests other than a possible silent session refresh.

## Not covered here (and why)

- **Every tutorial's prose and every launch route** — the definition unit tests pin complete
  navigation coverage, bilingual content and each guide's useful depth. This browser journey samples
  both navigation groups and both header behaviours.
