import { useContext } from "react";
import { ActionIcon, Tooltip } from "@mantine/core";
import { IconHelpCircle, IconPlayerPlay } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { TutorialContext } from "../tutorials/context";

export default function TutorialButton() {
  const { t } = useTranslation();
  const tutorials = useContext(TutorialContext);
  if (!tutorials) return null;

  const { resumeTour, startCurrent, openLibrary } = tutorials;
  const label = t(resumeTour ? "tutorials.resume" : startCurrent ? "tutorials.launch" : "tutorials.label");
  const launch = resumeTour ?? startCurrent ?? openLibrary;
  const Icon = resumeTour ? IconPlayerPlay : IconHelpCircle;
  return (
    <Tooltip label={label} events={{ hover: true, focus: true, touch: false }}>
      <ActionIcon size={44} aria-label={label} aria-haspopup="dialog" onClick={(event) => launch(event.currentTarget)}>
        <Icon size={18} aria-hidden />
      </ActionIcon>
    </Tooltip>
  );
}
