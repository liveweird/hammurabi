import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Anchor, VisuallyHidden } from "@mantine/core";
import type { WebLink } from "../utils/conformance";

/**
 * A link out of the app (to Toadie's web app, or to a result's evidence): it opens in a new tab with no opener and no referrer, and says so
 * to a screen reader. [link] is the branded result of `webLink` (no other value has the type), so there is no way to draw an unchecked `href`; the
 * children are Toadie's text or ours, always React nodes.
 */
export default function ConformanceLink({
  link,
  children,
  size = "sm",
  monospace = false,
}: {
  link: WebLink;
  children: ReactNode;
  size?: "xs" | "sm";
  monospace?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <Anchor href={link.href} target="_blank" rel="noopener noreferrer" size={size} ff={monospace ? "monospace" : undefined}>
      {children}
      <VisuallyHidden>{t("conformance.link.newTab")}</VisuallyHidden>
    </Anchor>
  );
}
