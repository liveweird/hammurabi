import { describe, expect, test } from "vitest";
import i18n from "../i18n";
import type { NotificationItem } from "../api/notifications";
import { describeNotification } from "./notificationText";

const t = i18n.t.bind(i18n);

const notice = (over: Partial<NotificationItem> = {}): NotificationItem => ({
  id: 1,
  type: "STATUS_CHANGED",
  seen: false,
  createdAt: 0,
  actorId: 7,
  actorName: "Ada",
  adrId: 42,
  adrKey: "ADR-0042",
  adrName: "Use Postgres",
  otherAdrId: null,
  otherAdrKey: null,
  detail: null,
  ...over,
});

describe("describeNotification", () => {
  test.each<[Partial<NotificationItem>, string]>([
    [{ type: "ROLE_ASSIGNED", detail: "DRIVER" }, "Ada gave you a role on ADR-0042: Driver"],
    [{ type: "ROLE_REMOVED", detail: "INFORMED" }, "Ada took your role on ADR-0042 away: Informed"],
    [{ type: "STATUS_CHANGED", detail: "IN_REVIEW" }, "Ada changed the status of ADR-0042 to In review"],
    [{ type: "STATUS_CHANGED", detail: "SENT_BACK" }, "Ada sent ADR-0042 back to draft"],
    [{ type: "STATUS_CHANGED", detail: "WITHDRAWN" }, "Ada changed the status of ADR-0042 to Withdrawn"],
    [{ type: "DISCUSSION_POSTED", detail: "ESCALATION" }, "Ada posted on ADR-0042: Escalation"],
    [{ type: "DISCUSSION_SETTLED", detail: "QUESTION" }, "Ada marked your question on ADR-0042 as answered"],
    [{ type: "DISCUSSION_SETTLED", detail: "ISSUE" }, "Ada resolved your entry on ADR-0042: Issue"],
    [{ type: "DISCUSSION_SETTLED", detail: "ESCALATION" }, "Ada resolved your entry on ADR-0042: Escalation"],
    [{ type: "ADR_EXPIRED", detail: "2026-11-30", actorId: null, actorName: null }, "ADR-0042 expired: its expiry date 2026-11-30 has passed"],
    [{ type: "ADR_SUPERSEDED", otherAdrId: 43, otherAdrKey: "ADR-0043" }, "ADR-0042 was superseded by ADR-0043"],
    [{ type: "SUCCESSOR_LINKED", otherAdrId: 43, otherAdrKey: "ADR-0043" }, "Ada proposed ADR-0043 to replace ADR-0042"],
    [{ type: "SUCCESSOR_ACCEPTED", otherAdrId: 42, otherAdrKey: "ADR-0042", adrKey: "ADR-0043" }, "Ada accepted ADR-0043 to replace ADR-0042"],
    [{ type: "SUCCESSOR_UNLINKED", otherAdrId: 43, otherAdrKey: "ADR-0043" }, "Ada detached ADR-0043: it no longer replaces ADR-0042"],
    [
      { type: "PREDECESSOR_ENDED", otherAdrId: 42, otherAdrKey: "ADR-0042", adrKey: "ADR-0043", detail: "WITHDRAWN" },
      "ADR-0042, which ADR-0043 was set to replace, is now Withdrawn",
    ],
    [
      { type: "PREDECESSOR_ENDED", otherAdrId: 42, otherAdrKey: "ADR-0042", adrKey: "ADR-0043", detail: "EXPIRED", actorId: null, actorName: null },
      "ADR-0042, which ADR-0043 was set to replace, is now Expired",
    ],
    [{ type: "EXPIRY_REMINDER", detail: "2026-12-01", actorId: null, actorName: null }, "ADR-0042 expires on 2026-12-01"],
    [{ type: "EXPIRY_CHANGED", detail: "2027-03-31" }, "Ada changed the expiry date of ADR-0042 to 2027-03-31"],
    [{ type: "EXPIRY_CHANGED", detail: null }, "Ada removed the expiry date of ADR-0042"],
    [{ type: "CONFORMANCE_REPORT", detail: "9,6", actorId: null, actorName: null }, "ADR-0042: 9 non-compliant, 6 overdue"],
    [{ type: "CONFORMANCE_REPORT", detail: "0,0", actorId: null, actorName: null }, "ADR-0042: 0 non-compliant, 0 overdue"],
    [{ type: "CONFORMANCE_REPORT", detail: "0,12", actorId: null, actorName: null }, "ADR-0042: 0 non-compliant, 12 overdue"],
    [{ type: "CONFORMANCE_REPORT", detail: "007,000000001", actorId: null, actorName: null }, "ADR-0042: 7 non-compliant, 1 overdue"],
    [{ type: "CONFORMANCE_REPORT", detail: "999999999,999999999", actorId: null, actorName: null }, "ADR-0042: 999999999 non-compliant, 999999999 overdue"],
    [{ type: "WAIVER_REQUESTED" }, "ADR-0042: a waiver was requested"],
    [{ type: "WAIVER_DECIDED", detail: "APPROVED,2027-06-30" }, "ADR-0042: your waiver was approved until 2027-06-30"],
    [{ type: "WAIVER_DECIDED", detail: "REJECTED" }, "ADR-0042: your waiver request was rejected"],
    [{ type: "WAIVER_DECIDED", detail: "REVOKED" }, "ADR-0042: your waiver was revoked"],
    [{ type: "WAIVER_DECIDED", detail: "EXPIRED,2027-06-30", actorId: null, actorName: null }, "ADR-0042: your waiver expired (its last day was 2027-06-30)"],
    [{ type: "WAIVER_DECIDED", detail: "EXTENDED,2027-09-30" }, "ADR-0042: your waiver was extended until 2027-09-30"],
    [{ type: "WAIVER_EXPIRY_REMINDER", detail: "2027-06-30", actorId: null, actorName: null }, "ADR-0042: your waiver ends on 2027-06-30"],
  ])("%j reads as one sentence", (over, sentence) => {
    expect(describeNotification(notice(over), t)).toBe(sentence);
  });

  test("a notice with no actor is the system's", () => {
    expect(describeNotification(notice({ type: "ROLE_ASSIGNED", detail: "APPROVER", actorId: null, actorName: null }), t)).toBe("The system gave you a role on ADR-0042: Approver");
  });

  test("a detail this build does not know shows as sent, a missing one as a dash", () => {
    expect(describeNotification(notice({ type: "STATUS_CHANGED", detail: "PARKED" }), t)).toBe("Ada changed the status of ADR-0042 to PARKED");
    expect(describeNotification(notice({ type: "ROLE_ASSIGNED", detail: "OWNER" }), t)).toContain(": OWNER");
    expect(describeNotification(notice({ type: "DISCUSSION_POSTED", detail: "POLL" }), t)).toContain(": POLL");
    expect(describeNotification(notice({ type: "DISCUSSION_SETTLED", detail: null }), t)).toBe("Ada resolved your entry on ADR-0042: —");
    expect(describeNotification(notice({ type: "STATUS_CHANGED", detail: null }), t)).toContain("to —");
    expect(describeNotification(notice({ type: "SUCCESSOR_LINKED", otherAdrKey: null }), t)).toBe("Ada proposed — to replace ADR-0042");
    expect(describeNotification(notice({ type: "PREDECESSOR_ENDED", detail: "PARKED" }), t)).toContain("is now PARKED");
    expect(describeNotification(notice({ type: "PREDECESSOR_ENDED", detail: null }), t)).toContain("is now —");
  });

  test.each([null, "", "9", "9,", ",6", "9,6,1", "9;6", "9, 6", " 9,6", "9,6 ", "-1,6", "+1,6", "1.5,6", "1e3,6", "٣,٤", "１,２", "1234567890,1", "1,1234567890", "NaN,1", "9,6\n", "9\n,6"])(
    "a weekly report whose detail is %j reads without numbers",
    (detail) => {
      expect(describeNotification(notice({ type: "CONFORMANCE_REPORT", detail, actorId: null, actorName: null }), t)).toBe("ADR-0042: its conformance needs a look");
    },
  );

  test.each([null, "", "APPROVED", "APPROVED,", "APPROVED,2027-6-30", "APPROVED,2027-06-30,x", "EXPIRED", "EXPIRED,soon", "EXTENDED", "EXTENDED,", "EXTENDED,soon", "EXTENDED,2027-9-30", "EXTENDED,2027-09-30,x", "extended,2027-09-30", "EXTENDED,2027-09-30\n", "REJECTED,2027-06-30", "REVOKED,", "PARKED", "approved,2027-06-30", "APPROVED,２０２７-06-30", "APPROVED,2027-06-30\n"])(
    "a waiver outcome whose detail is %j reads without a state or a day",
    (detail) => {
      expect(describeNotification(notice({ type: "WAIVER_DECIDED", detail }), t)).toBe("ADR-0042: your waiver request was decided");
    },
  );

  test.each([null, "", "soon", "2027-6-30", "2027-06-3", "20270630", "2027-06-30,x", " 2027-06-30", "2027-06-30 ", "2027-06-30\n", "２０２７-06-30", "APPROVED,2027-06-30"])(
    "a waiver expiry reminder whose detail is %j reads without a day",
    (detail) => {
      expect(describeNotification(notice({ type: "WAIVER_EXPIRY_REMINDER", detail, actorId: null, actorName: null }), t)).toBe("ADR-0042: your waiver ends soon");
    },
  );

  test("the waiver notices read in Polish as the email does", async () => {
    await i18n.changeLanguage("pl");
    try {
      const pl = i18n.t.bind(i18n);
      expect(describeNotification(notice({ type: "WAIVER_REQUESTED" }), pl)).toBe("ADR-0042: złożono wniosek o zwolnienie");
      expect(describeNotification(notice({ type: "WAIVER_DECIDED", detail: "APPROVED,2027-06-30" }), pl)).toBe("ADR-0042: zatwierdzono Twoje zwolnienie do 2027-06-30");
      expect(describeNotification(notice({ type: "WAIVER_DECIDED", detail: "REJECTED" }), pl)).toBe("ADR-0042: odrzucono Twój wniosek o zwolnienie");
      expect(describeNotification(notice({ type: "WAIVER_DECIDED", detail: "REVOKED" }), pl)).toBe("ADR-0042: cofnięto Twoje zwolnienie");
      expect(describeNotification(notice({ type: "WAIVER_DECIDED", detail: "EXPIRED,2027-06-30" }), pl)).toBe("ADR-0042: Twoje zwolnienie wygasło (ostatni dzień: 2027-06-30)");
      expect(describeNotification(notice({ type: "WAIVER_DECIDED", detail: "EXTENDED,2027-09-30" }), pl)).toBe("ADR-0042: przedłużono Twoje zwolnienie do 2027-09-30");
      expect(describeNotification(notice({ type: "WAIVER_DECIDED", detail: "?" }), pl)).toBe("ADR-0042: rozpatrzono Twój wniosek o zwolnienie");
      expect(describeNotification(notice({ type: "WAIVER_EXPIRY_REMINDER", detail: "2027-06-30" }), pl)).toBe("ADR-0042: Twoje zwolnienie kończy się 2027-06-30");
      expect(describeNotification(notice({ type: "WAIVER_EXPIRY_REMINDER", detail: "soon" }), pl)).toBe("ADR-0042: Twoje zwolnienie wkrótce się kończy");
    } finally {
      await i18n.changeLanguage("en");
    }
  });

  test("the weekly report reads in Polish as the email does", async () => {
    await i18n.changeLanguage("pl");
    try {
      const pl = i18n.t.bind(i18n);
      expect(describeNotification(notice({ type: "CONFORMANCE_REPORT", detail: "9,6" }), pl)).toBe("ADR-0042: niezgodne: 9, zaległe: 6");
      expect(describeNotification(notice({ type: "CONFORMANCE_REPORT", detail: "9" }), pl)).toBe("ADR-0042: warto sprawdzić jego zgodność");
    } finally {
      await i18n.changeLanguage("en");
    }
  });

  test("a type this build does not know shows its raw name", () => {
    expect(describeNotification(notice({ type: "FROM_THE_FUTURE" as NotificationItem["type"] }), t)).toBe("FROM_THE_FUTURE");
  });

  test("the words follow the viewer's language and are the ADR pages' own", async () => {
    await i18n.changeLanguage("pl");
    try {
      expect(describeNotification(notice({ type: "ROLE_ASSIGNED", detail: "DRIVER" }), i18n.t.bind(i18n))).toBe("Ada przypisał/a Ci rolę w ADR-0042: Prowadzący/a");
      expect(describeNotification(notice({ type: "STATUS_CHANGED", detail: "ACTIVE" }), i18n.t.bind(i18n))).toBe("Ada zmienił/a status ADR-0042 na „Obowiązujący”");
      expect(describeNotification(notice({ type: "STATUS_CHANGED", detail: "SENT_BACK" }), i18n.t.bind(i18n))).toBe("Ada odesłał/a ADR-0042 do szkicu");
      expect(describeNotification(notice({ type: "PREDECESSOR_ENDED", adrKey: "ADR-0043", otherAdrKey: "ADR-0042", detail: "CANCELLED" }), i18n.t.bind(i18n))).toBe(
        "ADR-0042, który miał zostać zastąpiony przez ADR-0043, ma teraz status „Anulowany”",
      );
    } finally {
      await i18n.changeLanguage("en");
    }
  });
});
