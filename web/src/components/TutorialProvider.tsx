import { lazy, Suspense, useCallback, useEffect, useRef, useState, type ReactNode } from "react";
import { Button, Modal, SimpleGrid, Stack, Title } from "@mantine/core";
import { IconPlayerPlay } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { useLocation, useNavigate } from "react-router-dom";
import { TutorialContext } from "../tutorials/context";
import { appTour, featureTutorials, type TutorialStep } from "../tutorials/definitions";
import type { NavSection } from "../utils/navigation";
import ErrorBoundary from "./ErrorBoundary";

const TutorialRunner = lazy(() => import("./TutorialRunner"));

type Launch = {
  steps: readonly TutorialStep[];
  pending?: { to: string; id: number };
  playback?: { index: number; paused: boolean };
};

export default function TutorialProvider({ children, sections }: { children: ReactNode; sections: NavSection[] }) {
  const { t } = useTranslation();
  const location = useLocation();
  const path = location.pathname.replace(/\/$/, "") || "/";
  const navigate = useNavigate();
  const [libraryOpen, setLibraryOpen] = useState(false);
  const [launch, setLaunch] = useState<Launch | null>(null);
  const [locationKey, setLocationKey] = useState(location.key);
  const origin = useRef<HTMLButtonElement | null>(null);
  const navigationId = useRef(0);
  const previous = useRef({ locationKey: location.key, active: false });
  const allowed = new Set(sections.flatMap((section) => section.items.map((leaf) => leaf.to)));

  // Only the chooser's own navigation can carry a launch to a different route. In
  // particular, keeping a draft and later visiting that page should not launch a guide.
  if (locationKey !== location.key) {
    setLocationKey(location.key);
    setLibraryOpen(false);
    if (launch?.pending?.to === path && launch.pending.id === location.state?.tutorialLaunch) {
      setLaunch({ steps: launch.steps });
    } else {
      setLaunch(null);
    }
  }

  const paused = launch?.playback?.paused ? launch.playback : undefined;
  const running = launch !== null && !launch.pending && !paused && (launch.steps === appTour || allowed.has(path));
  const active = libraryOpen || running;
  const restoreFocus = useCallback(() => {
    const trigger = origin.current;
    requestAnimationFrame(() => {
      if (trigger?.isConnected) trigger.focus({ preventScroll: true });
    });
  }, []);
  const pauseAppTour = useCallback((index: number) => {
    setLaunch({ steps: appTour, playback: { index, paused: true } });
    restoreFocus();
  }, [restoreFocus]);

  useEffect(() => {
    const from = previous.current;
    previous.current = { locationKey: location.key, active };
    if (from.locationKey !== location.key && from.active && !active) restoreFocus();
  }, [active, location.key, restoreFocus]);

  function closeLibrary() {
    setLibraryOpen(false);
    restoreFocus();
  }

  function closeTutorial() {
    setLaunch(null);
    restoreFocus();
  }

  function startAppTour() {
    setLibraryOpen(false);
    setLaunch({ steps: appTour, playback: paused && { index: paused.index, paused: false } });
  }

  function startFeature(to: string) {
    const steps = allowed.has(to) ? featureTutorials[to] : undefined;
    if (!steps) return;
    setLibraryOpen(false);
    if (to === path) {
      setLaunch({ steps });
      return;
    }

    // The draft guard may interrupt this navigation with a confirmation dialog.
    // Give that dialog the surviving shell trigger as its focus return target.
    origin.current?.focus({ preventScroll: true });
    const id = ++navigationId.current;
    setLaunch({ steps, pending: { to, id } });
    void navigate(to, { state: { tutorialLaunch: id } });
  }

  const startCurrent = allowed.has(path) && featureTutorials[path] ? (trigger: HTMLButtonElement) => {
    origin.current = trigger;
    startFeature(path);
  } : undefined;

  return (
    <TutorialContext.Provider value={{
      openLibrary: (trigger) => {
        origin.current = trigger;
        if (!paused) setLaunch(null);
        setLibraryOpen(true);
      },
      startCurrent,
      resumeTour: paused && ((trigger) => {
        origin.current = trigger;
        startAppTour();
      }),
      active,
      showTourNavigation: running && launch.steps === appTour,
    }}>
      {children}
      {libraryOpen && (
        <Modal
          opened onClose={closeLibrary} title={t("tutorials.label")} size="lg" centered returnFocus={false}
          closeButtonProps={{ "aria-label": t("common.action.close") }}
        >
          <Stack gap="lg">
            <Button
              data-autofocus
              style={{ alignSelf: "start" }}
              leftSection={<IconPlayerPlay size={16} aria-hidden />}
              onClick={startAppTour}
            >
              {t(paused ? "tutorials.resume" : "tutorials.quickTour")}
            </Button>
            <SimpleGrid cols={{ base: 1, xs: 2 }} spacing="lg">
              {sections.map(({ label, items }) => (
                <Stack key={label} gap={4}>
                  <Title order={3} size="sm" mb={4}>{t(label)}</Title>
                  {items.map((leaf) => (
                    <Button
                      key={leaf.to}
                      variant="subtle"
                      color="gray"
                      size="compact-sm"
                      justify="flex-start"
                      onClick={() => startFeature(leaf.to)}
                    >
                      {t(leaf.label)}
                    </Button>
                  ))}
                </Stack>
              ))}
            </SimpleGrid>
          </Stack>
        </Modal>
      )}
      {running && (
        <ErrorBoundary fallback={
          <Modal
            opened onClose={closeTutorial} title={t("common.errorBoundary.title")} returnFocus={false}
            closeButtonProps={{ "aria-label": t("common.action.close") }}
          >
            {t("common.errorBoundary.message")}
          </Modal>
        }>
          <Suspense fallback={null}>
            <TutorialRunner
              definitions={launch.steps}
              feature={launch.steps !== appTour}
              pathname={location.pathname}
              initialStep={launch.playback?.index}
              onPause={launch.steps === appTour ? pauseAppTour : undefined}
              onClose={closeTutorial}
            />
          </Suspense>
        </ErrorBoundary>
      )}
    </TutorialContext.Provider>
  );
}
