import { createContext } from "react";

export const TutorialContext = createContext<{
  openLibrary: (trigger: HTMLButtonElement) => void;
  startCurrent?: (trigger: HTMLButtonElement) => void;
  resumeTour?: (trigger: HTMLButtonElement) => void;
  active: boolean;
  showTourNavigation: boolean;
} | null>(null);
