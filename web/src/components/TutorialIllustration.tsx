import type { ParseKeys } from "i18next";
import type { ComponentType } from "react";
import { useTranslation } from "react-i18next";
import classes from "./TutorialIllustration.module.css";

export type TutorialIllustrationKind =
  | "decisionFlow"
  | "daci"
  | "teamDirectory"
  | "tagTaxonomy"
  | "accountAccess"
  | "featureControl";

function DecisionFlowIllustration() {
  const { t } = useTranslation();
  const stages = ["problem", "draft", "review", "active"] as const;
  return (
    <div className={classes.decisionFlow} aria-hidden="true">
      {stages.map((stage, index) => (
        <div className={classes.flowPart} key={stage}>
          <div className={`${classes.flowNode} ${index === stages.length - 1 ? classes.activeNode : ""}`}>
            <span className={classes.stepNumber}>{index + 1}</span>
            <strong>{t(`tutorials.illustrations.decisionFlow.${stage}`)}</strong>
          </div>
          {index < stages.length - 1 && <span className={classes.arrow}>→</span>}
        </div>
      ))}
    </div>
  );
}

function DaciIllustration() {
  const { t } = useTranslation();
  const roles = ["driver", "approver", "contributors", "informed"] as const;
  return (
    <div className={classes.daci} aria-hidden="true">
      <div className={classes.decisionCard}>{t("tutorials.illustrations.daci.decision")}</div>
      <div className={classes.roleGrid}>
        {roles.map((role, index) => (
          <div className={classes.roleCard} key={role}>
            <span>{"DACI"[index]}</span>
            <strong>{t(`tutorials.illustrations.daci.${role}`)}</strong>
            <small>{t(`tutorials.illustrations.daci.${role}Hint`)}</small>
          </div>
        ))}
      </div>
    </div>
  );
}

function TeamDirectoryIllustration() {
  const { t } = useTranslation();
  return (
    <div className={classes.teamDirectory} aria-hidden="true">
      <div className={classes.teamCard}>
        <strong>{t("tutorials.illustrations.teamDirectory.team")}</strong>
        <span>{t("tutorials.illustrations.teamDirectory.description")}</span>
      </div>
      <span className={classes.downArrow}>↓</span>
      <div className={classes.managerCard}>
        <span className={classes.avatar}>M</span>
        <div>
          <small>{t("tutorials.illustrations.teamDirectory.manager")}</small>
          <strong>{t("tutorials.illustrations.teamDirectory.managerName")}</strong>
        </div>
      </div>
    </div>
  );
}

function TagTaxonomyIllustration() {
  const { t } = useTranslation();
  return (
    <div className={classes.taxonomy} aria-hidden="true">
      <div className={classes.categoryCard}>
        <small>{t("tutorials.illustrations.tagTaxonomy.category")}</small>
        <strong>{t("tutorials.illustrations.tagTaxonomy.categoryName")}</strong>
      </div>
      <span className={classes.branch}>↙ ↓ ↘</span>
      <div className={classes.tagRow}>
        {(["customer", "internal", "platform"] as const).map((tag) => (
          <span key={tag}>{t(`tutorials.illustrations.tagTaxonomy.${tag}`)}</span>
        ))}
      </div>
    </div>
  );
}

function AccountAccessIllustration() {
  const { t } = useTranslation();
  return (
    <div className={classes.accountAccess} aria-hidden="true">
      <div className={classes.personCard}>
        <span className={classes.avatar}>A</span>
        <strong>{t("tutorials.illustrations.accountAccess.account")}</strong>
      </div>
      <div className={classes.accessLinks}>
        <span>{t("tutorials.illustrations.accountAccess.role")}</span>
        <span>{t("tutorials.illustrations.accountAccess.language")}</span>
        <span>{t("tutorials.illustrations.accountAccess.features")}</span>
      </div>
    </div>
  );
}

function FeatureControlIllustration() {
  const { t } = useTranslation();
  return (
    <div className={classes.featureControl} aria-hidden="true">
      <div className={classes.featureHeading}>
        <strong>{t("tutorials.illustrations.featureControl.feature")}</strong>
        <span>{t("tutorials.illustrations.featureControl.mfa")}</span>
      </div>
      <div className={classes.userRows}>
        <div><span>{t("tutorials.illustrations.featureControl.userA")}</span><b className={classes.on}>{t("tutorials.illustrations.featureControl.enabled")}</b></div>
        <div><span>{t("tutorials.illustrations.featureControl.userB")}</span><b className={classes.off}>{t("tutorials.illustrations.featureControl.disabled")}</b></div>
      </div>
      <small className={classes.bulk}>{t("tutorials.illustrations.featureControl.bulk")}</small>
    </div>
  );
}

const ILLUSTRATIONS: Record<TutorialIllustrationKind, ComponentType> = {
  decisionFlow: DecisionFlowIllustration,
  daci: DaciIllustration,
  teamDirectory: TeamDirectoryIllustration,
  tagTaxonomy: TagTaxonomyIllustration,
  accountAccess: AccountAccessIllustration,
  featureControl: FeatureControlIllustration,
};

const DESCRIPTIONS: Record<TutorialIllustrationKind, ParseKeys> = {
  decisionFlow: "tutorials.illustrations.decisionFlow.description",
  daci: "tutorials.illustrations.daci.description",
  teamDirectory: "tutorials.illustrations.teamDirectory.figureDescription",
  tagTaxonomy: "tutorials.illustrations.tagTaxonomy.description",
  accountAccess: "tutorials.illustrations.accountAccess.description",
  featureControl: "tutorials.illustrations.featureControl.description",
};

export default function TutorialIllustration({ kind }: { kind: TutorialIllustrationKind }) {
  const { t } = useTranslation();
  const Illustration = ILLUSTRATIONS[kind];
  return (
    <figure className={classes.figure} aria-label={t(DESCRIPTIONS[kind])}>
      <Illustration />
    </figure>
  );
}
