// The changelog is a build-time artifact: entries are authored here (newest first) and bundled
// into the SPA, so it can only change with a deploy — never at runtime. The newest entry's
// version must equal APP_VERSION in ./version.ts (the shell's eager import — this file stays
// out of the main bundle): a release adds the entry AND bumps that literal; entries.test.ts
// pins the pair. Bodies are markdown, one per language (content, not chrome — hence not in
// locales/); keep the phrases tests assert on in plain text runs, and follow the Polish style
// conventions (inclusive slash forms, active voice).
interface ChangelogEntry {
  version: string;
  /** Release date, YYYY-MM-DD. Keep entries newest first and preserve authoring order on the same date. */
  date: string;
  /** Markdown body, English. */
  en: string;
  /** Markdown body, Polish. */
  pl: string;
}

export const CHANGELOG: readonly ChangelogEntry[] = [
  {
    version: "1.10.0",
    date: "2026-12-16",
    en: `**Hammurabi 1.10.0 — guided tutorials for the whole workspace.**

- **Help on every sidebar page.** Use the question mark immediately before Search to start a short guide for My work, Decision log, ADRs, Teams, Tags, Users or Feature flags. The available guides follow the pages your account can access.
- **One tutorial library.** Open Tutorials from the account menu to choose any available guide or start the quick app tour. A guide selected there opens its page before it begins.
- **Walk through at your pace.** Use Back and Next, finish with Done, or leave with Abandon or Escape. You can also pause the quick app tour and resume it at the same step from the header or tutorial library.
- **Visual explanations in your language.** English and Polish walkthroughs include compact diagrams for the ADR lifecycle, DACI roles, teams, tag categories, account access and feature flags. Tutorials explain the interface without changing workspace data.
- **For operators:** no migration, API change or new setting.`,
    pl: `**Hammurabi 1.10.0 — samouczki dla całej przestrzeni pracy.**

- **Pomoc na każdej stronie menu bocznego.** Użyj znaku zapytania bezpośrednio przed wyszukiwaniem, aby uruchomić krótki przewodnik po Mojej pracy, Dzienniku decyzji, ADR-ach, Zespołach, Tagach, Użytkownikach/czkach lub Flagach funkcji. Dostępne przewodniki odpowiadają stronom, do których Twoje konto ma dostęp.
- **Jedna biblioteka samouczków.** Otwórz Samouczki w menu konta, aby wybrać dostępny przewodnik albo rozpocząć szybkie oprowadzenie po aplikacji. Przewodnik wybrany z biblioteki najpierw otwiera właściwą stronę.
- **Przechodź we własnym tempie.** Używaj Wstecz i Dalej, zakończ przyciskiem Gotowe albo wyjdź przez Porzuć lub klawisz Escape. Szybkie oprowadzenie możesz też wstrzymać i wznowić od tego samego kroku z nagłówka lub biblioteki.
- **Wizualne objaśnienia w Twoim języku.** Angielskie i polskie przewodniki zawierają zwięzłe diagramy cyklu życia ADR-u, ról DACI, zespołów, kategorii tagów, dostępu do kont i flag funkcji. Samouczki objaśniają interfejs bez zmieniania danych przestrzeni pracy.
- **Dla administratorów/ek wdrożenia:** bez migracji, zmian API i nowych ustawień.`,
  },
  {
    version: "1.9.6",
    date: "2026-12-14",
    en: `**Hammurabi 1.9.6 — fairer limits, clearer conflicts, stricter settings.**

- **Exports and search are shared fairly.** One person can run one bulk export at a time and use at most half of the full-text search capacity, so nobody can keep everyone else waiting. A bulk export that streams for longer than five minutes is stopped (the download fails); export files are never cached by the browser.
- **Clearer messages when something is in the way.** When Hammurabi refuses a change because of the ADR's state (a successor chain that is too long or would loop, a predecessor not yet active, too many waivers, a tag in use, your lens limit), it now says which, instead of a generic conflict.
- **Very long name or email filters** on the Users and Teams pages are refused instead of searched.
- **For operators:** no migration. Settings are stricter, so check yours before upgrading a production deployment:
  - **On/off settings must be exactly \`true\` or \`false\`** (\`True\`, \`yes\` or \`" true"\` now stop startup, naming the setting).
  - **Email must be encrypted in production:** \`SMTP_STARTTLS=false\` stops startup unless the new \`SMTP_SSL=true\` (implicit TLS, usually port 465); the server's certificate name is always checked.
  - **\`CORS_ALLOWED_HOSTS\`** admits only https origins in production, and a bare \`*\` stops startup (list the hosts, or \`*.example.com\`).
  - New: \`ADRS_EXPORT_DEADLINE_SECONDS\` (default 300). Kubernetes: a 5-second \`preStop\` pause and a 50-second grace period; the JVM's direct memory is capped at 48 MB. The startup class cache now also covers the ADR pages.`,
    pl: `**Hammurabi 1.9.6 — uczciwsze limity, jaśniejsze konflikty, ściślejsze ustawienia.**

- **Eksport i wyszukiwanie są dzielone sprawiedliwie.** Jedna osoba może naraz prowadzić jeden eksport zbiorczy i używać co najwyżej połowy możliwości wyszukiwania pełnotekstowego, więc nikt nie zablokuje pozostałych. Eksport zbiorczy trwający dłużej niż pięć minut zostaje przerwany (pobieranie się nie udaje); przeglądarka nigdy nie zapisuje plików eksportu w pamięci podręcznej.
- **Jaśniejsze komunikaty, gdy coś stoi na przeszkodzie.** Gdy Hammurabi odrzuca zmianę z powodu stanu ADR-a (zbyt długi lub zapętlony łańcuch następców, poprzednik jeszcze nieaktywny, za dużo zwolnień, używany tag, limit Twoich widoków), mówi teraz, o który powód chodzi, zamiast ogólnego konfliktu.
- **Bardzo długie filtry imienia lub adresu e-mail** na stronach Użytkownicy i Zespoły są odrzucane zamiast wyszukiwane.
- **Dla administratorów/ek wdrożenia:** bez migracji. Ustawienia są ściślejsze, więc sprawdź je przed aktualizacją wdrożenia produkcyjnego:
  - **Ustawienia włącz/wyłącz muszą mieć wartość dokładnie \`true\` albo \`false\`** (\`True\`, \`yes\` czy \`" true"\` blokują teraz start i wskazują ustawienie).
  - **Poczta musi być szyfrowana na produkcji:** \`SMTP_STARTTLS=false\` blokuje start, chyba że nowe \`SMTP_SSL=true\` (szyfrowanie od początku połączenia, zwykle port 465); nazwa certyfikatu serwera jest zawsze sprawdzana.
  - **\`CORS_ALLOWED_HOSTS\`** dopuszcza na produkcji tylko źródła https, a samo \`*\` blokuje start (wymień hosty albo użyj \`*.example.com\`).
  - Nowe: \`ADRS_EXPORT_DEADLINE_SECONDS\` (domyślnie 300). Kubernetes: 5-sekundowa pauza \`preStop\` i 50 sekund na zamknięcie; pamięć bezpośrednia JVM jest ograniczona do 48 MB. Pamięć podręczna klas ładowanych przy starcie obejmuje teraz także strony ADR-ów.`,
  },
  {
    version: "1.9.5",
    date: "2026-12-14",
    en: `**Hammurabi 1.9.5 — Okta sessions warn before they end.**

- **A warning before an Okta session ends.** A session started with Okta still ends 12 hours after you signed in. Five minutes before that, an orange notice at the top of every page says when, so you can save your work; once the time has passed it says the session has ended. The sign-in page that follows says your session reached its time limit, in every tab you had open.
- **At the limit, Okta asks for your credentials again.** Hammurabi now asks Okta for a sign-in no older than the session limit and refuses an older one, so an Okta browser session that has been open all day can no longer sign you straight back in.
- **For administrators:** an Okta link that cannot be used right now (Okta sign-in is off, the provider changed, the account is an administrator or uses email two-step sign-in) stays on the account and shows as **Inactive** in the *Single sign-on* panel, with the reason. It works again when the reason goes away; remove it if that should not happen.
- **Easier to read:** filled buttons and coloured status text meet the WCAG AA contrast ratio in the light and the dark theme.
- **For operators:** no migration. The Okta ID token must now carry \`auth_time\` (Okta's does). After upgrading, try one Okta sign-in: if it fails and the audit log shows \`login.sso_failure\` with \`reason=auth_time_missing\`, your provider omits the claim; \`auth_time_too_old\` means it ignores \`max_age\`. Until that is fixed, people sign in with their password.`,
    pl: `**Hammurabi 1.9.5 — sesje Okta ostrzegają przed końcem.**

- **Ostrzeżenie przed końcem sesji Okta.** Sesja rozpoczęta przez Okta nadal kończy się 12 godzin po zalogowaniu. Pięć minut wcześniej pomarańczowy komunikat u góry każdej strony podaje godzinę końca, żebyś zdążył/a zapisać pracę; po tym czasie informuje, że sesja się skończyła. Strona logowania, która się potem pojawia, mówi, że sesja osiągnęła limit czasu, we wszystkich otwartych kartach.
- **Po upływie limitu Okta znów pyta o dane logowania.** Hammurabi prosi teraz Okta o logowanie nie starsze niż limit sesji i odrzuca starsze, więc sesja Okta otwarta w przeglądarce przez cały dzień nie zaloguje Cię już ponownie bez pytania.
- **Dla administratorów/ek:** powiązanie z Okta, z którego nie da się teraz skorzystać (logowanie przez Okta jest wyłączone, zmienił się dostawca, konto jest administratorskie albo używa dwuetapowego logowania e-mailem), zostaje na koncie i jest oznaczone jako **Nieaktywne** w panelu *Logowanie jednokrotne*, z podaniem powodu. Zacznie znów działać, gdy powód zniknie; usuń je, jeśli tak nie powinno być.
- **Lepsza czytelność:** wypełnione przyciski i kolorowy tekst statusów spełniają wymóg kontrastu WCAG AA w motywie jasnym i ciemnym.
- **Dla administratorów/ek wdrożenia:** bez migracji. Token ID z Okta musi teraz zawierać \`auth_time\` (token Okta go zawiera). Po aktualizacji spróbuj raz zalogować się przez Okta: jeśli się nie uda, a dziennik audytu pokazuje \`login.sso_failure\` z \`reason=auth_time_missing\`, dostawca pomija to pole; \`auth_time_too_old\` oznacza, że ignoruje \`max_age\`. Do czasu poprawki logujcie się hasłem.`,
  },
  {
    version: "1.9.4",
    date: "2026-12-13",
    en: `**Hammurabi 1.9.4 — Okta sessions have a time limit.**

- **A session started with Okta ends 12 hours after you signed in**, however much you use Hammurabi in between; you then sign in with Okta again. Text you had not saved in an open form is lost when that happens. Sessions started with a password work as before.
- **Why.** Until now such a session lasted as long as you kept using it, so someone removed in Okta kept the session they already had open. Unlinking the account from Okta, or deleting it, still ends the session at once.
- **For operators:** the limit is \`SSO_SESSION_MAX_HOURS\` (1 to 720, default 12); a blank or out-of-range value refuses startup, whether Okta sign-in is on or off. No migration. Sessions started with Okta before the upgrade keep the old behaviour until they end; to end them at once, change \`JWT_SECRET\` (this signs everyone out). Removing a person in Okta does not remove their Hammurabi password: delete the account in Hammurabi when someone leaves.`,
    pl: `**Hammurabi 1.9.4 — sesje Okta mają limit czasu.**

- **Sesja rozpoczęta przez Okta kończy się 12 godzin po zalogowaniu**, niezależnie od tego, jak dużo w tym czasie korzystasz z Hammurabi; potem logujesz się przez Okta ponownie. Tekst, którego nie zapisałeś/aś w otwartym formularzu, wtedy przepada. Sesje rozpoczęte hasłem działają jak dotąd.
- **Dlaczego.** Dotąd taka sesja trwała tak długo, jak długo z niej korzystałeś/aś, więc osoba usunięta w Okta zachowywała sesję, którą miała już otwartą. Rozłączenie konta z Okta albo jego usunięcie nadal kończy sesję od razu.
- **Dla osób obsługujących wdrożenie:** limit ustawia \`SSO_SESSION_MAX_HOURS\` (od 1 do 720, domyślnie 12); wartość pusta albo spoza zakresu blokuje start, niezależnie od tego, czy logowanie przez Okta jest włączone. Bez migracji. Sesje rozpoczęte przez Okta przed aktualizacją działają po staremu, dopóki się nie skończą; aby zakończyć je od razu, zmień \`JWT_SECRET\` (to wylogowuje wszystkich). Usunięcie osoby w Okta nie usuwa jej hasła w Hammurabi: gdy ktoś odchodzi, usuń jego/jej konto w Hammurabi.`,
  },
  {
    version: "1.9.3",
    date: "2026-12-06",
    en: `**Hammurabi 1.9.3 — ready for "Not applicable" results from Toadie.**

- **Applies to:** the conformance panel knows a seventh status, **Not applicable**: the automated check found that it does not apply to an asset in scope (for example a web coverage check on a repository with no web module). It has its own count, badge, filter option and a one-line explanation under the counts when any asset has it. It is not a waiver: nobody approved it and it has no end date, and like any result it goes stale after the rule's freshness window, so the asset is checked again.
- **For operators:** no migration. Install this version before the Toadie version that reports the new status: an older Hammurabi answers "Toadie cannot be used right now" for a page of assets that holds one. The weekly conformance report is unchanged (a not-applicable asset is not owed anything).`,
    pl: `**Hammurabi 1.9.3 — gotowość na wyniki „Nie dotyczy” z Toadie.**

- **Zakres stosowania:** panel zgodności zna siódmy status, **Nie dotyczy**: kontrola automatyczna ustaliła, że nie ma zastosowania do zasobu objętego zakresem (na przykład kontrola pokrycia interfejsu webowego w repozytorium bez modułu webowego). Ma własny licznik, plakietkę, opcję filtra i jednozdaniowe wyjaśnienie pod licznikami, gdy jakiś zasób go ma. To nie jest zwolnienie: nikt go nie zatwierdził i nie ma daty końca, a jak każdy wynik przedawnia się po oknie świeżości reguły, więc zasób zostanie sprawdzony ponownie.
- **Dla administratorów/ek wdrożenia:** bez migracji. Zainstaluj tę wersję przed wersją Toadie, która zgłasza nowy status: starszy Hammurabi odpowiada „Z Toadie nie można teraz korzystać” dla strony zasobów, na której jest taki zasób. Cotygodniowy raport zgodności się nie zmienia (zasób z wynikiem „Nie dotyczy” nie ma zaległości).`,
  },
  {
    version: "1.9.2",
    date: "2026-12-06",
    en: `**Hammurabi 1.9.2 — connecting to a Toadie running beside it.**

- **For operators:** nothing changes in the application. When Hammurabi runs with Docker Compose and Toadie runs as its own Compose stack on the same machine, start Hammurabi with the new override file \`docker-compose.real-toadie.yaml\` (the README explains it). It connects the two stacks directly.
- **Why:** on OrbStack the usual \`host.docker.internal\` address points at a range Hammurabi never calls, for security reasons, so the scope preview and the conformance views answered "unavailable". The override avoids that address; the security rule stays as it is.`,
    pl: `**Hammurabi 1.9.2 — połączenie z Toadie działającym obok.**

- **Dla administratorów/ek wdrożenia:** w samej aplikacji nic się nie zmienia. Gdy Hammurabi działa w Docker Compose, a Toadie jako osobny stos Compose na tym samym komputerze, uruchom Hammurabiego z nowym plikiem nakładki \`docker-compose.real-toadie.yaml\` (opisuje go README). Łączy on oba stosy bezpośrednio.
- **Dlaczego:** w OrbStacku zwykły adres \`host.docker.internal\` wskazuje zakres, z którym Hammurabi ze względów bezpieczeństwa nigdy się nie łączy, więc podgląd zakresu i widoki zgodności odpowiadały „niedostępne”. Nakładka omija ten adres; reguła bezpieczeństwa pozostaje bez zmian.`,
  },
  {
    version: "1.9.1",
    date: "2026-12-04",
    en: `**Hammurabi 1.9.1 — rule texts safe for Toadie 2.45.**

- **Applies to:** the scope query and the instructions (a rule's own and each override's) can no longer contain the invisible left-to-right and right-to-left marks (U+061C, U+200E, U+200F). Such a mark can make the text on the ADR page read differently from what Toadie checks, so saving it is refused with an error, and so is a scope preview. Remove the mark and save again.
- **Sending rules to Toadie:** Toadie 2.45.0 refuses a rule whose name or instructions contain invisible text-direction characters. Hammurabi now leaves them out of what it sends, so a rule is never stuck because of them. ADR names keep the marks right-to-left text needs.
- **For operators:** no migration; works with Toadie 2.44 and 2.45. A rule Toadie 2.45.0 refused for such a character while Hammurabi 1.9.0 was running is sent again within the hour.`,
    pl: `**Hammurabi 1.9.1 — teksty reguł zgodne z Toadie 2.45.**

- **Zakres stosowania:** zapytanie zakresu i instrukcje (reguły i każdego wyjątku) nie mogą już zawierać niewidocznych znaczników kierunku tekstu (U+061C, U+200E, U+200F). Taki znacznik może sprawić, że tekst na stronie ADR-a czyta się inaczej niż to, co sprawdza Toadie, więc zapis z nim kończy się błędem, podobnie jak podgląd zakresu. Usuń znacznik i zapisz ponownie.
- **Wysyłanie reguł do Toadie:** Toadie 2.45.0 odrzuca regułę, której nazwa lub instrukcje zawierają niewidoczne znaki kierunku tekstu. Hammurabi pomija je teraz w tym, co wysyła, więc reguła nigdy przez nie nie utknie. Nazwy ADR-ów zachowują znaczniki potrzebne tekstom pisanym od prawej do lewej.
- **Dla administratorów/ek wdrożenia:** bez migracji; działa z Toadie 2.44 i 2.45. Reguła, którą Toadie 2.45.0 odrzucił z powodu takiego znaku, gdy działał Hammurabi 1.9.0, zostanie wysłana ponownie w ciągu godziny.`,
  },
  {
    version: "1.9.0",
    date: "2026-12-02",
    en: `**Hammurabi 1.9.0 — Okta sign-in.**

- **Sign in with Okta.** When your administrator has turned it on, the sign-in page offers **Sign in with Okta** (or the name your organisation uses) beside the password form. You sign in at Okta and come back signed in, on the page you were heading for. Your password keeps working.
- **Who can use it.** An administrator links your account to your Okta user on the user's edit page. Okta sign-in then works only while the verified email Okta reports matches your account's. Administrator accounts and accounts with email two-step sign-in can't be linked; they keep using their password.
- **Signing out.** Signing out ends your Hammurabi session only, not your Okta session. Linking or unlinking an account, changing its email or role, or turning on its email two-step sign-in signs that person out everywhere.
- **For operators:** off by default (\`SSO_ENABLED=false\`). Setting it up (the Okta app, the issuer, the client secret, the redirect address) is described in the README, "Connecting to Okta". One additive migration (V29); rolling back to 1.8.x is possible after the 1.9.0 rollback note in \`persistence.md\`. It was tested against a stand-in identity provider, not a live Okta tenant: confirm that your Okta ID token carries \`email\` and \`email_verified\` before you turn it on.`,
    pl: `**Hammurabi 1.9.0 — logowanie przez Okta.**

- **Logowanie przez Okta.** Gdy administrator/ka je włączy, strona logowania pokazuje obok formularza hasła przycisk **Zaloguj się przez Okta** (albo nazwę używaną w Twojej organizacji). Logujesz się w Okta i wracasz zalogowany/a, na stronę, na którą się wybierałeś/aś. Twoje hasło nadal działa.
- **Kto może z niego korzystać.** Administrator/ka łączy Twoje konto z Twoim użytkownikiem Okta na stronie edycji użytkownika. Logowanie przez Okta działa wtedy tylko, gdy zweryfikowany adres e-mail podany przez Okta zgadza się z adresem Twojego konta. Kont administratorów i kont z dwuetapowym logowaniem przez e-mail nie można połączyć; ich właściciele dalej logują się hasłem.
- **Wylogowanie.** Wylogowanie kończy tylko sesję w Hammurabi, nie sesję w Okta. Połączenie lub rozłączenie konta, zmiana jego adresu e-mail lub roli albo włączenie dwuetapowego logowania przez e-mail wylogowuje tę osobę ze wszystkich sesji.
- **Dla osób obsługujących wdrożenie:** domyślnie wyłączone (\`SSO_ENABLED=false\`). Konfigurację (aplikacja w Okta, wydawca, sekret klienta, adres powrotu) opisuje README, sekcja „Connecting to Okta”. Jedna migracja addytywna (V29); powrót do wersji 1.8.x jest możliwy po przeczytaniu notatki o wycofaniu wersji 1.9.0 w \`persistence.md\`. Funkcję przetestowano z zastępczym dostawcą tożsamości, nie z prawdziwą instancją Okta: przed włączeniem sprawdź, czy token ID z Okta zawiera \`email\` i \`email_verified\`.`,
  },
  {
    version: "1.8.0",
    date: "2026-12-02",
    en: `**Hammurabi 1.8.0 — Waiver follow-ups.**

- **Waiver requests in My work.** If you are an ADR's Approver, **Needs your action** now lists the waiver requests waiting for your decision: the asset, the ADR, who asked, when, and until when. Each opens the waiver's card on the ADR page. Your own requests are not listed, a request whose day has already passed can only be rejected, and the list shows the 12 oldest and says when there are more.
- **The last day on an Exempt asset.** In an ADR's list of assets, an exempt asset now reads **Exempt until** its last day, linked to its waiver's card.
- **Extend a waiver in one step.** The ADR's Approver (or an administrator) can press **Extend** on a waiver in force and move its last day later, up to the ADR's expiry, with an optional note. The history stays in one waiver: the extension is shown on the card (who extended it and when) and its note sits beside the approval's. Nobody can extend a waiver they asked for themselves, unless they are an administrator. The person who asked is told, and Toadie reads the asset as Exempt until the new day.
- **A reminder before a waiver ends.** The person who asked for a waiver is told in the bell and in the email digest a few days before its last day (7 by default), so they can ask for an extension in time. It has its own switch in your notification preferences, on by default; no reminder is sent when the decision ends first or when the new day was only just granted.
- **For operators:** this release adds two migrations (V27 and V28, both additive) and one optional setting, \`ADRS_WAIVERS_REMINDER_DAYS\` (7 by default; 0 turns the reminder off). It needs no newer Toadie than 1.7.0 did (2.42.0 or later). Rolling back to 1.7.x is possible, but read the 1.8.0 rollback notes in \`persistence.md\` first: delete the extension events from the history before rolling back, or a 1.7.x build fails to show the history of an ADR that holds one.`,
    pl: `**Hammurabi 1.8.0 — dalsze usprawnienia zwolnień.**

- **Prośby o zwolnienie w widoku Moja praca.** Jeśli zatwierdzasz dany ADR, sekcja **Wymaga Twojego działania** pokazuje teraz prośby o zwolnienie czekające na Twoją decyzję: zasób, ADR, kto poprosił, kiedy i do kiedy. Każda z nich otwiera kartę zwolnienia na stronie ADR-a. Twoje własne prośby nie są wyświetlane, prośbę, której dzień już minął, można tylko odrzucić, a lista pokazuje 12 najstarszych próśb i mówi, gdy jest ich więcej.
- **Ostatni dzień przy zwolnionym zasobie.** Na liście zasobów ADR-a zwolniony zasób pokazuje teraz **Zwolnienie do** i ostatni dzień, z odnośnikiem do karty zwolnienia.
- **Przedłużenie zwolnienia jednym krokiem.** Osoba zatwierdzająca ADR (albo administrator/ka) może nacisnąć **Przedłuż** przy obowiązującym zwolnieniu i przesunąć jego ostatni dzień później, najdalej do daty wygaśnięcia ADR-a, z opcjonalną notatką. Historia zostaje w jednym zwolnieniu: przedłużenie widać na karcie (kto i kiedy je zrobił), a jego notatka stoi obok notatki zatwierdzenia. Nikt nie może przedłużyć zwolnienia, o które sam/sama poprosił/a, chyba że jest administratorem/ką. Osoba, która poprosiła, dostaje powiadomienie, a Toadie traktuje zasób jako zwolniony do nowego dnia.
- **Przypomnienie przed końcem zwolnienia.** Osoba, która poprosiła o zwolnienie, dowiaduje się kilka dni przed jego ostatnim dniem (domyślnie 7) — w dzwonku i w e-mailowym podsumowaniu — i może w porę poprosić o przedłużenie. Ma własny przełącznik w ustawieniach powiadomień, domyślnie włączony; przypomnienie nie przychodzi, gdy decyzja kończy się wcześniej albo gdy nowy dzień dopiero co przyznano.
- **Dla osób obsługujących wdrożenie:** to wydanie dodaje dwie migracje (V27 i V28, obie addytywne) oraz jedno opcjonalne ustawienie, \`ADRS_WAIVERS_REMINDER_DAYS\` (domyślnie 7; 0 wyłącza przypomnienie). Nie wymaga nowszego Toadie niż wersja 1.7.0 (2.42.0 lub nowsze). Powrót do wersji 1.7.x jest możliwy, ale najpierw przeczytaj notatki o wycofaniu wersji 1.8.0 w \`persistence.md\`: przed powrotem usuń z historii zdarzenia przedłużeń, bo inaczej wersja 1.7.x nie wyświetli historii ADR-a, który takie zdarzenie zawiera.`,
  },
  {
    version: "1.7.0",
    date: "2026-12-01",
    en: `**Hammurabi 1.7.0 — Waivers.**

- **Waivers.** When one asset cannot follow a decision yet, anyone signed in can ask for a waiver: on an ADR's **Applies to** tab, press **Request waiver** on the asset's row (or type its name with **Request a waiver**), give a reason and the last day it should last. The ADR's Approver approves it until a day of their choosing (no later than the one asked for, nor the ADR's expiry), rejects it, or later revokes it. Nobody can approve a waiver they asked for themselves, unless they are an administrator.
- An approved waiver is sent to Toadie, which then reads the asset as **Exempt** until the waiver's last day. The next day the waiver expires on its own and the asset is checked again. When the decision ends (withdrawn, superseded, expired or deleted), Toadie is told that none of its waivers apply any more.
- **Who is told.** The ADR's Driver and Approver hear of a new request, and the person who asked hears whether it was approved (and until when), rejected, revoked, or expired — in the bell and in the email digest. Two new switches in your notification preferences cover them.
- **Per-asset overrides.** In the **Applies to** form, the Driver (or, once the decision is in force, the Approver) can now give single assets their own way of checking — a manual review under an automated rule, or the reverse — picked from the preview's sample or typed in. The conformance panel's explanation of "stale" now covers both kinds when a rule uses both.
- **For operators:** waivers need Toadie 2.42.0 or later; with an older Toadie, approvals are kept in Hammurabi and sent once Toadie can take them. The integration is still off until an administrator switches it on. This release adds one migration (V26, additive). Rolling back to 1.6.x is possible, but read the 1.7.0 rollback note in \`persistence.md\` first. With the integration on, \`MAIL_APP_URL\` must now be at most 1,965 characters (it was 1,984).`,
    pl: `**Hammurabi 1.7.0 — zwolnienia.**

- **Zwolnienia.** Gdy jeden zasób nie może jeszcze stosować się do decyzji, każda zalogowana osoba może poprosić o zwolnienie: na karcie **Zakres stosowania** ADR-a naciśnij **Wnioskuj o zwolnienie** w wierszu zasobu (albo wpisz jego nazwę po wybraniu **Złóż wniosek o zwolnienie**), podaj powód i ostatni dzień, do którego ma obowiązywać. Osoba zatwierdzająca ADR zatwierdza je do wybranego przez siebie dnia (nie później niż ten, o który proszono, ani niż data wygaśnięcia ADR-a), odrzuca je albo później cofa. Nikt nie może zatwierdzić zwolnienia, o które sam/sama poprosił/a, chyba że jest administratorem/ką.
- Zatwierdzone zwolnienie trafia do Toadie, które od tej chwili traktuje zasób jako **Zwolniony** aż do ostatniego dnia zwolnienia. Następnego dnia zwolnienie samo wygasa, a zasób znów podlega sprawdzaniu. Gdy decyzja przestaje obowiązywać (wycofana, zastąpiona, wygasła albo usunięta), Toadie dowiaduje się, że żadne z jej zwolnień już nie obowiązuje.
- **Kto dostaje powiadomienie.** Osoba prowadząca i osoba zatwierdzająca ADR dowiadują się o nowej prośbie, a osoba, która poprosiła, dowiaduje się, czy zwolnienie zatwierdzono (i do kiedy), odrzucono, cofnięto albo czy wygasło — w dzwonku i w e-mailowym podsumowaniu. Obejmują je dwa nowe przełączniki w ustawieniach powiadomień.
- **Wyjątki dla pojedynczych zasobów.** W formularzu **Zakres stosowania** osoba prowadząca (a gdy decyzja już obowiązuje — osoba zatwierdzająca) może teraz nadać wybranym zasobom własny sposób sprawdzania — ręczny przegląd przy regule automatycznej albo odwrotnie — wybierając je z próbki podglądu albo wpisując ich nazwy. Wyjaśnienie „nieaktualności” w panelu zgodności obejmuje oba rodzaje, gdy reguła korzysta z obu.
- **Dla osób obsługujących wdrożenie:** zwolnienia wymagają Toadie w wersji 2.42.0 lub nowszej; ze starszym Toadie zatwierdzenia są przechowywane w Hammurabi i wysyłane, gdy Toadie będzie mogło je przyjąć. Integracja nadal jest wyłączona, dopóki administrator/ka jej nie włączy. To wydanie dodaje jedną migrację (V26, addytywną). Powrót do wersji 1.6.x jest możliwy, ale najpierw przeczytaj notatkę o wycofaniu wersji 1.7.0 w \`persistence.md\`. Przy włączonej integracji \`MAIL_APP_URL\` może mieć teraz najwyżej 1965 znaków (wcześniej 1984).`,
  },
  {
    version: "1.6.0",
    date: "2026-11-30",
    en: `**Hammurabi 1.6.0 — Automated conformance.**

- Toadie can now take results from CI checks, and Hammurabi shows them. In an ADR's list of assets, an asset under an automated check shows its latest result: the verdict, the runner that reported it and when.
- Each such asset also says how long its result stays fresh, for example **Fresh until 2026-12-07 20:02**. Once the result is too old and the asset is stale, it reads **Result out of date since …** instead. The wording follows the asset's status as Toadie works it out, never your computer's clock.
- When a check could not run at all, the asset shows an orange **Check error** label and stays unknown until a real result arrives.
- The panel of a decision with an automated check now explains what "stale" means there: the newest result is older than the freshness window.
- **For operators:** the integration is still off until an administrator switches it on. Automated results need Toadie 2.41.0 or later; against 2.40.0 an automated asset simply has no result yet. There is no migration and no new setting, so rolling back to 1.5.x is safe.`,
    pl: `**Hammurabi 1.6.0 — automatyczna zgodność.**

- Toadie przyjmuje teraz wyniki sprawdzeń z CI, a Hammurabi je pokazuje. Na liście zasobów ADR-a zasób objęty automatycznym sprawdzeniem pokazuje swój ostatni wynik: werdykt, narzędzie, które go zgłosiło, i kiedy.
- Każdy taki zasób mówi też, jak długo jego wynik pozostaje aktualny, na przykład **Wynik aktualny do 2026-12-07 20:02**. Gdy wynik jest już za stary, a zasób ma status nieaktualny, widać zamiast tego **Wynik nieaktualny od …**. Treść wynika ze statusu zasobu, jaki ustala Toadie, nigdy z zegara Twojego komputera.
- Gdy sprawdzenia w ogóle nie udało się uruchomić, zasób ma pomarańczową etykietę **Błąd sprawdzenia** i pozostaje nieznany, dopóki nie przyjdzie prawdziwy wynik.
- Panel decyzji z automatycznym sprawdzeniem wyjaśnia teraz, co oznacza tam „nieaktualny”: najnowszy wynik jest starszy niż okno aktualności.
- **Dla osób obsługujących wdrożenie:** integracja nadal jest wyłączona, dopóki administrator/ka jej nie włączy. Wyniki automatyczne wymagają Toadie w wersji 2.41.0 lub nowszej; z wersją 2.40.0 zasób z automatycznym sprawdzeniem po prostu nie ma jeszcze wyniku. Nie ma migracji ani nowego ustawienia, więc powrót do wersji 1.5.x jest bezpieczny.`,
  },
  {
    version: "1.5.0",
    date: "2026-11-30",
    en: `**Hammurabi 1.5.0 — Manual conformance.**

- Under an ADR's **Conformance** panel there is now the list of the assets in its scope, worst first, which you can filter by status and by team. Each asset shows its latest review: the verdict, who gave it, when, and when the next review is due. A manual review that is past its date reads **Review overdue**.
- Links are optional. When an administrator sets \`TOADIE_BROWSER_URL\`, each asset and the rule link straight into Toadie's pages. A review's evidence is a link only when its host is on the \`TOADIE_EVIDENCE_HOSTS\` list; otherwise you see the host as plain text.
- **A weekly conformance report.** Every Monday (UTC), the Driver and the Approver of each decision in force that has a rule are told how many of its assets are non-compliant and how many reviews are overdue, in the bell and in the email digest, for example "ADR-0042: 9 non-compliant, 6 overdue". Nothing is sent when there is nothing to report. A new switch in your notification preferences covers it, and it is shown when the integration is on. \`CONFORMANCE_REPORT_INTERVAL_SECONDS\` sets the period, and 0 turns the report off.
- The integration is still off until an administrator switches it on, and nothing changes before that. With it on, the first report can arrive within minutes of the upgrade (a decision not yet reported is due at once), then weekly on Mondays.
- **For operators:** the review details and the report need Toadie 2.40.0 or later; against 2.39.0 the review cells show a dash and no report is sent. The upgrade is additive, so rolling back to 1.4.x is possible, but read the rollback note first: a report opt-out saved on 1.5.0 is erased when someone saves their notification preferences on 1.4.x.`,
    pl: `**Hammurabi 1.5.0 — ręczna zgodność.**

- W panelu **Zgodność** ADR-a jest teraz lista zasobów objętych jego zakresem, od najgorszych, którą można filtrować według statusu i zespołu. Każdy zasób pokazuje swój ostatni przegląd: wynik, kto go wystawił, kiedy oraz kiedy przypada następny. Ręczny przegląd po terminie jest oznaczony jako **Przegląd spóźniony**.
- Odnośniki są opcjonalne. Gdy administrator/ka ustawi \`TOADIE_BROWSER_URL\`, każdy zasób i reguła prowadzą wprost do stron Toadie. Dowód z przeglądu jest odnośnikiem tylko wtedy, gdy jego host znajduje się na liście \`TOADIE_EVIDENCE_HOSTS\`; w przeciwnym razie widać sam host, jako zwykły tekst.
- **Cotygodniowy raport zgodności.** W każdy poniedziałek (UTC) osoba prowadząca i osoba zatwierdzająca każdej obowiązującej decyzji, która ma regułę, dowiadują się, ile jej zasobów jest niezgodnych i ile przeglądów jest spóźnionych, w dzwonku i w e-mailowym podsumowaniu, na przykład „ADR-0042: niezgodne: 9, zaległe: 6”. Gdy nie ma nic do zgłoszenia, nic nie jest wysyłane. Nowy przełącznik w ustawieniach powiadomień obejmuje ten raport i jest widoczny, gdy integracja jest włączona. Okres raportu ustawia \`CONFORMANCE_REPORT_INTERVAL_SECONDS\`, a wartość 0 wyłącza raport.
- Integracja nadal jest wyłączona, dopóki administrator/ka jej nie włączy, a do tego czasu nic się nie zmienia. Po jej włączeniu pierwszy raport może dotrzeć w ciągu kilku minut od aktualizacji (decyzja, o której jeszcze nie raportowano, ma raport do wysłania od razu), a potem co tydzień w poniedziałki.
- **Dla osób obsługujących wdrożenie:** szczegóły przeglądów i raport wymagają Toadie w wersji 2.40.0 lub nowszej; z wersją 2.39.0 komórki przeglądu pokazują myślnik, a raport nie jest wysyłany. Aktualizacja jest addytywna, więc powrót do wersji 1.4.x jest możliwy, ale najpierw przeczytaj notatkę o wycofaniu: rezygnacja z raportu zapisana w wersji 1.5.0 jest usuwana, gdy ktoś zapisze ustawienia powiadomień w wersji 1.4.x.`,
  },
  {
    version: "1.4.0",
    date: "2026-11-29",
    en: `**Hammurabi 1.4.0 — Applies to.**

- An ADR can now say what it **applies to**. The new **Applies to** tab takes a scope query for the assets concerned, how compliance is checked (an automated check with a freshness period, or a manual check with a cadence and instructions) and an optional comply-by date. While you edit, a live preview shows how many assets match, by blueprint and team, with a sample and any problems in the query.
- An ADR with a scope enters review only when the query is accepted. The Approver sees the whole scope next to **Activate**. A decision in force can have its scope amended with a reason, but never emptied.
- A decision in force reaches Toadie as a rule, and stays up to date when the decision is amended, withdrawn, replaced, expires or is deleted. The **Conformance** panel shows how many assets the rule covers, their status and the health of the scope. Administrators also see delivery figures in telemetry.
- The integration is off until an administrator switches it on, and nothing changes before that. If it is switched off later, stored scopes are kept: an ADR that is not yet in force can still use **Remove scope**, and one in force keeps its scope until it is withdrawn or replaced.
- **For operators:** after restoring a database backup, follow the Toadie step of the backup and restore runbook. Rolling back to 1.3.x is possible, but read the rollback note first: an ADR deleted while on 1.3.x may stay enforced in Toadie until the remedy in that note is applied.`,
    pl: `**Hammurabi 1.4.0 — zakres stosowania.**

- ADR może teraz określać, czego **dotyczy**. Nowa karta **Zakres stosowania** zawiera zapytanie wskazujące zasoby, sposób sprawdzania zgodności (kontrolę automatyczną z okresem aktualności wyniku albo kontrolę ręczną z częstotliwością i instrukcją) oraz opcjonalny termin zgodności. Podczas edycji podgląd na żywo pokazuje, ile zasobów pasuje, w podziale na szablony i zespoły, wraz z przykładowymi zasobami i problemami w zapytaniu.
- ADR z zakresem trafia do przeglądu tylko wtedy, gdy zapytanie zostanie zaakceptowane. Osoba zatwierdzająca widzi cały zakres obok przycisku **Aktywuj**. Zakres obowiązującej decyzji można poprawić z uzasadnieniem, ale nie można go opróżnić.
- Obowiązująca decyzja trafia do Toadie jako reguła i pozostaje aktualna, gdy decyzja zostanie poprawiona, wycofana, zastąpiona, wygaśnie lub zostanie usunięta. Panel **Zgodność** pokazuje, ile zasobów obejmuje reguła, jaki mają status i w jakim stanie jest zakres. Administratorzy/administratorki widzą też w telemetrii dane o wysyłce.
- Integracja jest wyłączona, dopóki administrator/ka jej nie włączy, a do tego czasu nic się nie zmienia. Po późniejszym wyłączeniu zapisane zakresy zostają: ADR, który jeszcze nie obowiązuje, nadal może skorzystać z **Usuń zakres**, a obowiązujący zachowuje zakres, dopóki nie zostanie wycofany lub zastąpiony.
- **Dla osób obsługujących wdrożenie:** po odtworzeniu bazy z kopii zapasowej wykonaj krok dotyczący Toadie z procedury kopii zapasowych i odtwarzania. Powrót do wersji 1.3.x jest możliwy, ale najpierw przeczytaj notatkę o wycofaniu: ADR usunięty w wersji 1.3.x może nadal być egzekwowany w Toadie, dopóki nie zastosujesz opisanego tam środka zaradczego.`,
  },
  {
    version: "1.3.1",
    date: "2026-11-22",
    en: `**Hammurabi 1.3.1 — My work, tightened.**

- **Returned for rework** now appears only when someone else sent your ADR back. If you pull it back to the draft yourself, it shows "No progress" after a while, like any other draft.
- Switching **My role** keeps the current list on screen until the new one arrives, and screen readers hear the new counts. A returned draft now has an orange badge, like other items that need rework.
- When an active ADR can no longer be edited, the editor closes instead of staying open. Creating an ADR no longer reports a failure when only the follow-up refresh of the list fails.`,
    pl: `**Hammurabi 1.3.1 — dopracowana Moja praca.**

- Oznaczenie **Zwrócony do poprawy** pojawia się tylko wtedy, gdy ktoś inny cofnął Twój ADR. Jeśli sam/sama przeniesiesz go z powrotem do szkicu, po czasie pokaże „Brak postępu”, jak każdy inny szkic.
- Po zmianie filtra **Moja rola** bieżąca lista zostaje na ekranie, dopóki nie przyjdzie nowa, a czytnik ekranu odczytuje nowe liczby. Zwrócony szkic ma teraz pomarańczową etykietę, jak inne sprawy wymagające poprawek.
- Gdy obowiązującego ADR-u nie można już edytować, edytor się zamyka, zamiast zostać otwarty. Utworzenie ADR-u nie zgłasza już błędu, gdy nie powiedzie się tylko odświeżenie listy po zapisie.`,
  },
  {
    version: "1.3.0",
    date: "2026-11-22",
    en: `**Hammurabi 1.3.0 — My work.**

- **My work** is your landing page after sign-in. Filter the whole page by your DACI role and open the full list of ADRs you take part in.
- See what needs your action and what is worth watching. The page surfaces pending reviews, drafts returned for rework, inactivity, open escalations, and decisions nearing expiry.
- Catch up on seven days of activity, including document edits, questions, issues, and workflow changes. Follow a row to the ADR, its Validity section, or the relevant discussion tab.`,
    pl: `**Hammurabi 1.3.0 — Moja praca.**

- Po zalogowaniu otwiera się widok **Moja praca**. Przefiltruj cały widok według swojej roli DACI i przejdź do pełnej listy ADR-ów, w których bierzesz udział.
- Sprawdź, co wymaga Twojego działania i co warto obserwować. Widok pokazuje sprawy czekające na decyzję, szkice zwrócone do poprawy, brak postępów, otwarte eskalacje i decyzje bliskie wygaśnięcia.
- Przejrzyj aktywność z ostatnich siedmiu dni, w tym zmiany dokumentów i statusów, pytania i problemy. Po wybraniu wpisu przejdziesz do ADR-u, sekcji Ważność lub odpowiedniej karty dyskusji.`,
  },
  {
    version: "1.2.4",
    date: "2026-11-22",
    en: `**Hammurabi 1.2.4 — workspace refresh and ADR validity.**

- ADRs, Teams, Tags, Users, and Feature Flags share clearer headings and table layouts. Wide tables scroll independently on smaller screens. Home makes the main actions easier to find, and Changelog gives each release a consistent layout.
- Open **Validity** directly from **Expiring soon** or an expiry reminder. On an active ADR with an expiry date, the Approver or an administrator can choose **Extend validity** and select a later last day.
- The decision stays active. Lifecycle shows the new deadline, History records both dates, and expiry filters use the new date. Participants receive the existing expiry-change notice according to their preferences.`,
    pl: `**Hammurabi 1.2.4 — odświeżony interfejs i ważność ADR-ów.**

- Listy ADR-ów, zespołów, tagów, użytkowników i flag funkcji mają czytelniejsze nagłówki i układy tabel. Na mniejszych ekranach szerokie tabele można przewijać osobno. Na stronie głównej łatwiej znaleźć najważniejsze działania, a każde wydanie w Historii zmian ma spójny układ.
- Otwórz sekcję **Ważność** bezpośrednio z listy **Wkrótce wygasają** lub z przypomnienia. Gdy obowiązujący ADR ma datę wygaśnięcia, osoba zatwierdzająca lub administrator/ka może wybrać **Przedłuż ważność** i ustawić późniejszy ostatni dzień obowiązywania.
- Decyzja nadal obowiązuje. Cykl życia pokazuje nowy termin, Historia zapisuje obie daty, a filtry uwzględniają nową datę. Uczestnicy otrzymują powiadomienie o zmianie zgodnie ze swoimi preferencjami.`,
  },
  {
    version: "1.2.3",
    date: "2026-11-21",
    en: `**Hammurabi 1.2.3 — a clearer Decision log.**

- Compare ADR counts by status in a single grid. Select a count to open the filtered ADR list.
- Read pending reviews, upcoming expirations, and recent decisions in one panel. Reviews that need your decision and overdue ADRs are easy to spot.
- Browse decisions in force by category and tag. The page adapts to narrower screens and supports both themes.`,
    pl: `**Hammurabi 1.2.3 — czytelniejszy rejestr decyzji.**

- Porównaj liczbę ADR-ów według statusu w jednej siatce. Wybierz liczbę, aby otworzyć przefiltrowaną listę ADR-ów.
- Sprawdź oczekujące przeglądy, nadchodzące terminy wygaśnięcia i ostatnie decyzje w jednym panelu. Łatwo zauważysz przeglądy, które wymagają Twojej decyzji, i ADR-y po terminie.
- Przeglądaj obowiązujące decyzje według kategorii i tagów. Widok dopasowuje się do węższych ekranów i działa w obu motywach.`,
  },
  {
    version: "1.2.2",
    date: "2026-11-21",
    en: `**Hammurabi 1.2.2 — safer ADR edits.**

- Withdrawal and successor confirmations act on the ADR revision or link you saw. When someone changes an expiry date or discussion entry while you are editing it, the app asks you to reload before saving.
- The app asks before you leave an unsaved ADR or discussion draft. If editing closes while you are writing, you can still copy your text.
- ADR list totals and ZIP export limits stay consistent when other people make changes. Tag filters validate names before counting distinct tags, and the email digest honors the configured limit.
- For administrators, demo seeding checks that the browser endpoint and both containers belong to the same Compose stack. The backup and restore drill now tests upgrading existing discussion entries to their own revisions.`,
    pl: `**Hammurabi 1.2.2 — bezpieczniejsza edycja ADR-ów.**

- Potwierdzenie wycofania lub odłączenia następcy dotyczy wersji ADR-u albo powiązania widocznego w chwili otwarcia okna. Jeśli ktoś zmieni datę wygaśnięcia lub wpis w dyskusji w trakcie Twojej edycji, aplikacja poprosi o ponowne wczytanie przed zapisem.
- Aplikacja pyta o potwierdzenie przed opuszczeniem niezapisanego szkicu ADR-u lub wpisu w dyskusji. Jeśli możliwość edycji skończy się w trakcie pisania, nadal możesz skopiować swój tekst.
- Liczba wyników na liście ADR-ów i limit eksportu ZIP pozostają spójne, gdy inne osoby wprowadzają zmiany. Filtry sprawdzają nazwy tagów przed zliczeniem unikatowych wartości, a zbiorcze e-maile uwzględniają ustawiony limit.
- Dla administratorów/ek: skrypt danych przykładowych sprawdza, czy adres aplikacji i oba kontenery należą do tego samego projektu Compose. Próba kopii zapasowej i odtwarzania sprawdza teraz, czy po aktualizacji istniejące wpisy w dyskusji otrzymują własne wersje.`,
  },
  {
    version: "1.2.1",
    date: "2026-11-21",
    en: `**Hammurabi 1.2.1: tidy-up.**

- The history, the discussion and the notification list share one compact page switcher, and empty lists look the same everywhere.
- New notifications and what's new are marked in the app's own colour instead of red, which stays reserved for things that block you.
- If the app cannot load your account details, the account menu now says so instead of staying silent.
- Removing or demoting the last administrator is explained more reliably.
- Behind the scenes: tidier code and stricter automated checks, so mistakes are caught before a release.
- The memory labels of the telemetry panel are now translated into Polish.`,
    pl: `**Hammurabi 1.2.1: porządki.**

- Historia, dyskusja i lista powiadomień mają jeden wspólny, zwarty przełącznik stron, a puste listy wyglądają wszędzie tak samo.
- Nowe powiadomienia i nowości są oznaczone kolorem aplikacji zamiast czerwieni, która pozostaje zarezerwowana dla tego, co Cię blokuje.
- Jeśli aplikacja nie może wczytać danych Twojego konta, menu konta mówi o tym, zamiast milczeć.
- Usunięcie albo odebranie uprawnień ostatniemu administratorowi/ostatniej administratorce jest wyjaśniane bardziej niezawodnie.
- Za kulisami: uporządkowany kod i surowsze automatyczne kontrole, które wyłapują błędy przed wydaniem.
- Etykiety pamięci w panelu telemetrii są przetłumaczone.`,
  },
  {
    version: "1.2.0",
    date: "2026-11-21",
    en: `**Hammurabi 1.2.0: safety net.**

- One person's changes can no longer flood everyone's inbox. Each account may cause 200 notifications a day; past that, the people concerned still see every notification in the bell, but no email is sent for it. Notifications the app makes on its own (an ADR expiring, an expiry reminder) count towards the ADR's Approver, and an expiry reminder comes at most once a day.
- Changes to ADRs and their discussion are limited to 120 a minute per person. Past that, the app asks you to wait a moment instead of failing.
- When an ADR is cancelled, withdrawn or expires while another ADR is waiting to replace it, that successor's Driver and Approver are now told, and its history says so. The ended ADR no longer lists it as its successor; the successor keeps the link until its Driver removes it.
- For administrators: scripts to back up the database and restore it, with a step-by-step guide and a rehearsal that checks the whole round trip.`,
    pl: `**Hammurabi 1.2.0: siatka bezpieczeństwa.**

- Zmiany jednej osoby nie zaleją już niczyjej skrzynki. Każde konto może wywołać 200 powiadomień dziennie; ponad ten limit osoby, których to dotyczy, nadal widzą każde powiadomienie w dzwonku, ale nie dostają już o nim e-maila. Powiadomienia, które aplikacja tworzy sama (wygaśnięcie ADR-u, przypomnienie o wygaśnięciu), liczą się do limitu Zatwierdzającego/ej tego ADR-u, a przypomnienie o wygaśnięciu przychodzi najwyżej raz dziennie.
- Zmiany w ADR-ach i w ich dyskusji są ograniczone do 120 na minutę na osobę. Powyżej tego limitu aplikacja prosi o chwilę cierpliwości zamiast zgłaszać błąd.
- Gdy ADR zostaje anulowany, wycofany albo wygasa, a inny ADR czeka, żeby go zastąpić, Prowadzący/a i Zatwierdzający/a tego następcy dostają teraz powiadomienie, a jego historia to odnotowuje. Zakończony ADR nie wskazuje go już jako następcy; następca zachowuje powiązanie, dopóki jego Prowadzący/a go nie usunie.
- Dla administratorów/ek: skrypty do kopii zapasowej bazy danych i jej odtwarzania, z instrukcją krok po kroku i próbą, która sprawdza całą drogę w obie strony.`,
  },
  {
    version: "1.1.0",
    date: "2026-11-21",
    en: `**Hammurabi 1.1.0: write and see.**

- The long text fields (the problem, context, decision, alternatives and consequences, and the discussion) are now visual editors: bold, lists, headings, links, tables and code blocks look like they will on the page while you type. The Markdown view is one click away, and the app remembers which one you prefer.
- Text the visual editor cannot show (for example raw HTML or images) opens in the Markdown view, so nothing is lost. Opening an ADR and saving it without typing changes nothing in its history.
- The new Lifecycle tab on every ADR draws the whole workflow: every status, every move between them and who may make it. It marks where the ADR is now and highlights the moves you can make yourself; the same information is listed under the picture.`,
    pl: `**Hammurabi 1.1.0: pisz i patrz.**

- Długie pola tekstowe (problem, kontekst, decyzja, alternatywy i konsekwencje, a także dyskusja) są teraz edytorami wizualnymi: pogrubienia, listy, nagłówki, odnośniki, tabele i bloki kodu wyglądają podczas pisania tak jak na stronie. Widok Markdown jest o jedno kliknięcie, a aplikacja zapamiętuje, który wolisz.
- Tekst, którego edytor wizualny nie potrafi pokazać (na przykład surowy HTML albo obrazy), otwiera się w widoku Markdown, więc nic nie ginie. Otwarcie ADR-u i zapisanie go bez pisania nie zmienia niczego w jego historii.
- Nowa karta Cykl życia w każdym ADR-ze rysuje cały przebieg: każdy status, każde przejście między nimi i to, kto może je wykonać. Zaznacza, gdzie ADR jest teraz, i wyróżnia przejścia, które możesz wykonać sam/a; te same informacje są wypisane pod rysunkiem.`,
  },
  {
    version: "1.0.0",
    date: "2026-11-21",
    en: `**Hammurabi 1.0.0: the checkup.**

- A decision in force can no longer be ended behind its Approver's back. Only the Approver or an administrator changes the expiry date of an active ADR, and everyone on it is told when it changes.
- A successor now replaces an active ADR only after that ADR's Approver (or an administrator) accepts it. Until then the link is a proposal. Links that were waiting when you upgrade need that acceptance too.
- Sign-in is harder to attack: repeated wrong codes lock an account for longer, password changes are rate-limited, and unknown addresses are no longer written to the audit log.
- Every page now has its own browser tab title, and times are shown in your own time zone.
- The ADR list loads lighter, long histories read faster, and unused code is gone.
- For API clients (the API is now frozen): people are named \`…Id\`/\`…Name\`/\`…Deleted\` everywhere. The list filters are now \`participantId\`, \`participantRole\`, \`hasPredecessor\` and \`hasSuccessor\`. A discussion entry has a \`state\`, and notification preferences use the same shape for reading and saving. Saved lenses were converted, and old links still work.`,
    pl: `**Hammurabi 1.0.0: przegląd.**

- Obowiązującej decyzji nie da się już zakończyć za plecami osoby zatwierdzającej. Datę wygaśnięcia aktywnego ADR-u zmienia tylko Zatwierdzający/a albo administrator/ka, a wszyscy jego uczestnicy dostają o tym powiadomienie.
- Następca zastępuje aktywny ADR dopiero wtedy, gdy Zatwierdzający/a tego ADR-u (albo administrator/ka) go zaakceptuje. Do tego czasu powiązanie jest tylko propozycją. Powiązania oczekujące w chwili aktualizacji też wymagają takiej akceptacji.
- Logowanie jest lepiej chronione: powtarzane błędne kody blokują konto na dłużej, zmiany hasła mają limit, a nieznane adresy nie trafiają już do dziennika audytu.
- Każda strona ma własny tytuł karty w przeglądarce, a godziny są pokazywane w Twojej strefie czasowej.
- Lista ADR-ów ładuje się lżej, długie historie czytają się szybciej, a nieużywany kod zniknął.
- Dla klientów API (API jest teraz zamrożone): osoby są nazywane wszędzie \`…Id\`/\`…Name\`/\`…Deleted\`. Filtry listy to teraz \`participantId\`, \`participantRole\`, \`hasPredecessor\` i \`hasSuccessor\`. Wpis dyskusji ma pole \`state\`, a preferencje powiadomień mają ten sam kształt przy odczycie i zapisie. Zapisane widoki zostały przekonwertowane, a stare linki nadal działają.`,
  },
  {
    version: "0.9.0",
    date: "2026-11-21",
    en: `**Hammurabi 0.9.0: the decision log.**

- The new Decision log page, between Home and the ADRs, shows the whole log at a glance: how many ADRs are in each status, what is waiting for a decision, what expires soon, what was decided recently and what is in force.
- ADRs in review are listed with the longest wait first, and the ones waiting for you as the Approver are highlighted, with a link to your own review queue.
- The decisions in force are grouped by tag category and tag (an ADR appears under each of its tags, and ADRs without a tag have their own group). Each group shows its newest ADRs and a "+N more" link to the ADR list filtered to the rest.
- Expiring soon looks 30 days ahead by default and puts any date that has already passed first, marked Overdue.`,
    pl: `**Hammurabi 0.9.0: rejestr decyzji.**

- Nowa strona Rejestr decyzji, między stroną główną a listą ADR-ów, pokazuje cały rejestr na jednym ekranie: ile ADR-ów jest w każdym statusie, co czeka na decyzję, co wkrótce wygasa, co niedawno rozstrzygnięto i co obowiązuje.
- ADR-y w przeglądzie są wymienione od najdłużej czekających, a te, które czekają na Ciebie jako Zatwierdzającego/ą, są wyróżnione i prowadzą do Twojej kolejki przeglądów.
- Obowiązujące decyzje są pogrupowane według kategorii tagów i tagów (ADR pojawia się pod każdym ze swoich tagów, a ADR-y bez tagu mają własną grupę). Każda grupa pokazuje najnowsze ADR-y i odnośnik „+N więcej” do listy ADR-ów przefiltrowanej do pozostałych.
- Wkrótce wygasające domyślnie sięgają 30 dni w przód, a daty już minione są na początku i oznaczone jako po terminie.`,
  },
  {
    version: "0.8.0",
    date: "2026-11-21",
    en: `**Hammurabi 0.8.0: Markdown export.**

- The Export Markdown button on an ADR downloads it as one Markdown file in the adr-tools layout (status, context, decision, consequences), with the alternatives, the people by role and the tags added, and links to the ADR it replaces or is replaced by. Anyone who can read an ADR can export it.
- The Export (ZIP) button on the ADR list downloads every ADR the current search and filters select (up to 500) as one file each, plus an index.md listing them in number order. Narrow the filters if you hit the limit.
- File names are plain ASCII (ADR-0042-use-postgresql.md), so they travel safely between systems.`,
    pl: `**Hammurabi 0.8.0: eksport do Markdown.**

- Przycisk Eksportuj Markdown przy ADR-ze pobiera go jako jeden plik Markdown w układzie adr-tools (status, kontekst, decyzja, konsekwencje), z dodanymi rozważanymi alternatywami, osobami według ról i tagami oraz z odnośnikami do ADR-a, który zastępuje lub przez który został zastąpiony. Każdy, kto może przeczytać ADR, może go wyeksportować.
- Przycisk Eksportuj (ZIP) na liście ADR-ów pobiera wszystkie ADR-y wybrane przez bieżące wyszukiwanie i filtry (do 500), każdy jako osobny plik, wraz z plikiem index.md z listą w kolejności numerów. Jeśli trafisz na limit, zawęź filtry.
- Nazwy plików składają się wyłącznie ze znaków ASCII (ADR-0042-use-postgresql.md), więc bezpiecznie wędrują między systemami.`,
  },
  {
    version: "0.7.0",
    date: "2026-11-21",
    en: `**Hammurabi 0.7.0: send back and withdraw.**

- The Approver or the Driver can now send an ADR in review back to draft. Nothing is cleared (the content, the people and the tags stay), the Approver has to review it again, and sending it to review again re-checks the required fields.
- The Approver can withdraw a decision that is already in force. The ADR is closed for good, its open issues can still be resolved, and an ADR that was set to replace it cannot be activated until that link is removed.
- Sending back, withdrawing and cancelling ask for an optional reason, which the History shows under the move. Notifications and emails only say that the ADR was sent back or withdrawn, never why.
- Nobody can make themselves the Approver; once an ADR has been in review, only its Approver or an administrator can hand the role on.`,
    pl: `**Hammurabi 0.7.0: odsyłanie i wycofywanie.**

- Zatwierdzający/a lub Prowadzący/a może teraz odesłać ADR z przeglądu z powrotem do szkicu. Nic nie jest czyszczone (treść, osoby i tagi zostają), Zatwierdzający/a musi przejrzeć go ponownie, a ponowne wysłanie do przeglądu ponownie sprawdza wymagane pola.
- Zatwierdzający/a może wycofać decyzję, która już obowiązuje. ADR zostaje zamknięty na stałe, jego otwarte zgłoszenia nadal można rozwiązać, a ADR, który miał go zastąpić, nie może zostać aktywowany, dopóki to powiązanie nie zostanie usunięte.
- Odesłanie, wycofanie i anulowanie pytają o opcjonalny powód, który Historia pokazuje pod zmianą. Powiadomienia i e-maile mówią tylko, że ADR odesłano lub wycofano, nigdy dlaczego.
- Nikt nie może sam siebie uczynić Zatwierdzającym/ą; gdy ADR był już w przeglądzie, tylko jego Zatwierdzający/a lub administrator może przekazać tę rolę dalej.`,
  },
  {
    version: "0.6.0",
    date: "2026-11-21",
    en: `**Hammurabi 0.6.0: notify.**

- The bell in the header shows how many notifications you have not seen. Open it to read them, click one to go to its ADR (it is marked as seen), or mark them all as seen.
- You are told when you are given a role on an ADR or lose it, when an ADR you take part in changes status, expires or is superseded, and when a successor is linked to or detached from your ADR.
- Drivers and Approvers are told about new comments, questions, issues and escalations on their ADRs (Contributors too for comments and questions); the author hears when a question is answered or an issue resolved. You never get a notification for your own actions.
- Drivers and Approvers get a reminder two weeks before an active ADR expires, once for each expiry date.
- Notifications you have not seen after a few minutes are mailed to you in one digest, in your language. The new Notification preferences page, in the account menu, switches each kind off for the bell and for email separately.`,
    pl: `**Hammurabi 0.6.0: powiadomienia.**

- Dzwonek w nagłówku pokazuje, ile powiadomień jeszcze nie widziałeś/aś. Otwórz go, aby je przeczytać, kliknij powiadomienie, aby przejść do jego ADR-a (zostanie oznaczone jako przeczytane), albo oznacz wszystkie jako przeczytane.
- Dostajesz powiadomienie, gdy przypisano Ci rolę w ADR-ze lub ją utraciłeś/aś, gdy ADR, w którym uczestniczysz, zmienia status, wygasa lub zostaje zastąpiony, oraz gdy do Twojego ADR-a podłączono lub od niego odłączono następcę.
- Prowadzący/a i Zatwierdzający/a dostają powiadomienia o nowych komentarzach, pytaniach, zgłoszeniach i eskalacjach w swoich ADR-ach (Współtwórcy/czynie także o komentarzach i pytaniach); autor/ka dowiaduje się, gdy odpowiedziano na pytanie lub rozwiązano zgłoszenie. Nigdy nie dostajesz powiadomienia o własnych działaniach.
- Prowadzący/a i Zatwierdzający/a dostają przypomnienie na dwa tygodnie przed wygaśnięciem obowiązującego ADR-a, raz dla każdej daty wygaśnięcia.
- Powiadomienia, których nie przeczytasz w ciągu kilku minut, przychodzą e-mailem w jednym podsumowaniu, w Twoim języku. Nowa strona Preferencje powiadomień, w menu konta, wyłącza każdy rodzaj osobno dla dzwonka i dla e-maila.`,
  },
  {
    version: "0.5.0",
    date: "2026-11-21",
    en: `**Hammurabi 0.5.0: find.**

- The ADR list has a Search box: it looks through the name and the whole text of every ADR, ignores case and accents, ranks the best matches first and highlights what matched.
- The Filters panel adds created and updated date ranges, an expiry bound, and yes/no filters for open issues, "replaces another ADR" and "has a successor". Every filter combines with the others.
- A filtered or searched list is a link: copy the address to share the same view.
- Save a combination of filters as a lens, private or shared with everyone, and apply it in one click. Only its creator changes a lens; an administrator can remove a shared one.`,
    pl: `**Hammurabi 0.5.0: wyszukiwanie.**

- Lista ADR-ów ma pole Szukaj: przeszukuje nazwę i całą treść każdego ADR-a, ignoruje wielkość liter i polskie znaki, układa najlepsze trafienia na początku i podświetla to, co pasuje.
- Panel Filtry dodaje zakresy dat utworzenia i zmiany, granicę wygaśnięcia oraz filtry tak/nie: otwarte zgłoszenia, „zastępuje inny ADR” i „ma następcę”. Każdy filtr łączy się z pozostałymi.
- Przefiltrowana lub przeszukana lista to link: skopiuj adres, aby udostępnić ten sam widok.
- Zapisz zestaw filtrów jako soczewkę, prywatną albo udostępnioną wszystkim, i zastosuj ją jednym kliknięciem. Soczewkę zmienia tylko jej autor/ka; administrator/ka może usunąć udostępnioną.`,
  },
  {
    version: "0.4.0",
    date: "2026-11-21",
    en: `**Hammurabi 0.4.0: tags and successors.**

- Administrators curate tag categories on the new Tags page (seeded with Domain and Scope); each tag belongs to exactly one category.
- The Driver, the Approver or an administrator tags an ADR, also while it is active; the ADR list shows the tags and filters by them.
- A removed tag stays visible, struck through, on the ADRs that carry it until they are retagged.
- A draft can name the ADR it replaces. When it becomes active, the old ADR becomes Superseded, and both pages link to each other.
- A link that would close a loop is refused. The Driver, the Approver or an administrator of the old ADR can detach a successor that is still pending.
- The history records tag changes, successor links and the replacement.`,
    pl: `**Hammurabi 0.4.0: tagi i następcy.**

- Administratorzy/rki porządkują kategorie tagów na nowej stronie Tagi (na start: Domain i Scope); każdy tag należy do dokładnie jednej kategorii.
- Prowadzący/a, Zatwierdzający/a albo administrator/ka taguje ADR, także obowiązujący; lista ADR-ów pokazuje tagi i filtruje po nich.
- Usunięty tag pozostaje widoczny, przekreślony, na ADR-ach, które go mają, dopóki nie zostaną przetagowane.
- Szkic może wskazać ADR, który zastępuje. Gdy stanie się obowiązujący, stary ADR otrzymuje status Zastąpiony, a obie strony wskazują na siebie nawzajem.
- Powiązanie, które zamknęłoby pętlę, jest odrzucane. Prowadzący/a, Zatwierdzający/a albo administrator/ka starego ADR-u może odłączyć oczekującego następcę.
- Historia zapisuje zmiany tagów, powiązania z następcami i zastąpienie.`,
  },
  {
    version: "0.3.0",
    date: "2026-11-20",
    en: `**Hammurabi 0.3.0: discussion.**

- Every ADR page now has a Discussion tab: while an ADR is being drafted and reviewed, anyone can post a comment or ask a question, in Markdown with a preview.
- A question can be marked answered by its author, the Driver, the Approver or an administrator, and reopened.
- Once an ADR is active, the Issues tab takes issues and escalations. The Driver, the Approver or an administrator resolves one, optionally with a note, and can reopen it.
- Authors edit their own entries; an author or an administrator can delete one, which leaves a "deleted" placeholder. Everything stays readable in every status.
- The tabs show the unanswered questions and open issues, the ADR list has an Open issues column, and the history records every comment, question, issue and resolution.`,
    pl: `**Hammurabi 0.3.0: dyskusja.**

- Każdy ADR ma teraz kartę Dyskusja: gdy ADR jest szkicowany i przeglądany, każdy/a może dodać komentarz albo zadać pytanie, w Markdownie z podglądem.
- Pytanie może oznaczyć jako z odpowiedzią jego autor/ka, Prowadzący/a, Zatwierdzający/a albo administrator/ka, a także otworzyć je ponownie.
- Gdy ADR jest obowiązujący, karta Zgłoszenia przyjmuje zgłoszenia i eskalacje. Prowadzący/a, Zatwierdzający/a albo administrator/ka rozwiązuje zgłoszenie, opcjonalnie z uwagą, i może je otworzyć ponownie.
- Autorzy/ki edytują własne wpisy; autor/ka albo administrator/ka może wpis usunąć, a wtedy zostaje informacja „usunięto”. Wszystko pozostaje do przeczytania w każdym statusie.
- Karty pokazują pytania bez odpowiedzi i otwarte zgłoszenia, lista ADR-ów ma kolumnę Otwarte zgłoszenia, a historia zapisuje każdy komentarz, pytanie, zgłoszenie i rozwiązanie.`,
  },
  {
    version: "0.2.0",
    date: "2026-11-20",
    en: `**Hammurabi 0.2.0: Architecture Decision Records.**

- Raise an ADR with just its problem; it gets a number such as ADR-0001, and you become its Driver.
- Each ADR moves from problem raised through solution draft and review to active, or ends cancelled, withdrawn, expired or superseded. The buttons show only the moves your role allows.
- Responsibility follows DACI: one Driver, one Approver, and any number of Contributors and Informed people. The Driver and Contributors write the content, the Approver decides.
- Write the problem, context, decision, alternatives and consequences in Markdown, with a preview. Once an ADR is active its content is frozen; only the expiry date and the participants can still change.
- An active ADR expires on its own the day after its expiry date.
- Every change lands in the ADR's history, with who did it and when, in your language. If someone else changed the ADR first, you are offered a reload instead of overwriting their work.
- Browse the ADRs by name or key, status, or the ones you take part in; the filters live in the address, so a link reproduces them.`,
    pl: `**Hammurabi 0.2.0: rekordy decyzji architektonicznych.**

- Zgłoś ADR, podając tylko problem; dostaje numer, na przykład ADR-0001, a Ty zostajesz jego Prowadzącym/ą.
- Każdy ADR przechodzi od zgłoszonego problemu przez szkic rozwiązania i przegląd do statusu obowiązującego albo kończy jako anulowany, wycofany, wygasły lub zastąpiony. Przyciski pokazują tylko ruchy, które dopuszcza Twoja rola.
- Odpowiedzialność wynika z DACI: jeden/a Prowadzący/a, jeden/a Zatwierdzający/a oraz dowolnie wiele osób Współtworzących i Informowanych. Prowadzący/a i Współtwórcy/czynie piszą treść, Zatwierdzający/a decyduje.
- Pisz problem, kontekst, decyzję, alternatywy i konsekwencje w Markdownie, z podglądem. Gdy ADR jest obowiązujący, jego treść jest zamrożona; zmienić można jeszcze tylko datę wygaśnięcia i uczestników/czki.
- Obowiązujący ADR wygasa sam w dniu po dacie wygaśnięcia.
- Każda zmiana trafia do historii ADR-a, z informacją, kto jej dokonał i kiedy, w Twoim języku. Jeśli ktoś zmienił ADR przed Tobą, dostajesz propozycję ponownego wczytania zamiast nadpisania cudzej pracy.
- Przeglądaj ADR-y według nazwy lub klucza, statusu albo tych, w których bierzesz udział; filtry są zapisane w adresie, więc link je odtwarza.`,
  },
  {
    version: "0.1.0",
    date: "2026-11-17",
    en: `**Hammurabi 0.1.0: the foundation.**

- Sign in with your email and password, with an emailed one-time code as the second step (email MFA), and reset a forgotten password by email.
- Administrators manage users, with their feature flags and language; every user can change their own password.
- Feature flags, and teams, each with an optional manager.
- Light and dark themes, in English and Polish, and this changelog.
- An administrator's telemetry panel with the memory, storage, request and JVM figures of the server.
- The lapis lazuli Hammurabi brand, named for the glazed bricks of the Ishtar Gate in Babylon, and the Stele logo, after the basalt stele of the Code of Hammurabi.
- Architecture Decision Records (ADRs) arrive in the next version.`,
    pl: `**Hammurabi 0.1.0: fundament.**

- Zaloguj się adresem e-mail i hasłem, z jednorazowym kodem wysłanym e-mailem jako drugim krokiem (MFA e-mailem), a zapomniane hasło zresetuj e-mailem.
- Administratorzy/rki zarządzają użytkownikami/czkami, ich flagami funkcji i językiem; każda osoba może zmienić własne hasło.
- Flagi funkcji oraz zespoły, każdy z opcjonalnym kierownikiem/czką.
- Jasny i ciemny motyw, po angielsku i po polsku, oraz ten dziennik zmian.
- Panel telemetrii dla administratorów/rek z danymi serwera o pamięci, przestrzeni dyskowej, żądaniach i JVM.
- Marka Hammurabi w kolorze lazurytu (lapis lazuli), od szkliwionych cegieł Bramy Isztar w Babilonie, oraz logo Stela, od bazaltowej steli Kodeksu Hammurabiego.
- Rekordy decyzji architektonicznych (ADR) pojawią się w kolejnej wersji.`,
  },
];
