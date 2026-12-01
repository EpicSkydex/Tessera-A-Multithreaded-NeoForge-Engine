# Übergabe — Sitzung 2026-08-06

Für den nächsten Chat. Alles, was für ein nahtloses Weitermachen nötig ist. Die dauerhafte
Dokumentation ist [TESSERA.md](TESSERA.md) und [HANDOVER_PHASE_3.md](HANDOVER_PHASE_3.md) — dieses
Dokument ist der Sitzungsstand und wird beim nächsten Mal überflüssig.

---

## 0. Das Wichtigste zuerst

**Es gibt einen offenen, ungelösten Defekt, der jeden Produktivbetrieb blockiert: §4n, `PoiManager`.**
Er wurde heute Abend von einem Dritten auf dessen eigener Hardware gefunden, nicht von einer Messung
in diesem Repository. Details in HANDOVER_PHASE_3.md §4n und TESSERA.md §6a.

**Und es steht ein Bericht aus** — siehe Abschnitt 3. Der ist nicht optional; er ist der Grund,
warum das Paket überhaupt gebaut wurde.

---

## 0a. Die ersten fünf Minuten

```bash
cd "C:/Users/Admin/IdeaProjects/ServerEngine-NeoForge" && git log --oneline -5 && git status --short
```

1. **Lies §2 dieses Dokuments und §4n im HANDOVER_PHASE_3.** Bevor irgendetwas anderes passiert.
2. **Frag, ob der Kollege `parallel=false` gesetzt hat.** Wenn nicht, ist das die erste Nachricht,
   die rausgeht — sein Server korrumpiert sonst still weiter.
3. **Frag, ob der Bericht da ist** (Abschnitt 3).
4. **Starte keinen Server ungefragt.** Cleanroom und ATM10-Sandbox wollen beide Port 25565.

**Die Build-Nummer zählt bei jedem Build hoch.** 21.1.313 war der Stand am Sitzungsende; der nächste
Build ist eine andere Zahl, ohne dass sich sonst etwas geändert hat. Nicht verwirren lassen und
`sync_test_env.bat` / `run.bat` entsprechend nachziehen.

---

## 0b. Der Prompt für den nächsten Chat

Damit er nicht nur im verlorenen Chatverlauf steht:

> Du übernimmst Tessera, unsere multithreaded Minecraft-Server-Engine (Regionizer-Architektur,
> NeoForge-Fork für 1.21.1). Lies zuerst **HANDOVER_SESSION_2026-08-06.md** im Root von
> `C:\Users\Admin\IdeaProjects\ServerEngine-NeoForge` — das ist der Sitzungsstand und sagt dir alles,
> was du brauchst. Dann **TESSERA.md** (besonders §6a) und **HANDOVER_PHASE_3.md** (§4n der Blocker,
> §4k–§4m die Messungen, §4j die Reihenfolge, §9 die Arbeitsweise).
>
> Bestätige mir in zwei Sätzen, warum `-Dneoforge.tessera.parallel=false` derzeit die einzige
> verantwortbare Einstellung für einen Server ist, auf dem Leute spielen — und warum
> `0 violations of 36 620 678 checks` gleichzeitig wahr ist und darüber nichts aussagt.
>
> **DEIN AUFTRAG**
>
> 1. **Behebe den `PoiManager`-Defekt (§4n).** Das ist die Arbeit, nicht eine von mehreren Optionen.
>    Solange er offen ist, ist paralleles Ticking auf keinem echten Server einsetzbar, und alles
>    andere an dieser Engine ist damit wertlos. Reihenfolge: erst eine Prüfung an der Fundstelle,
>    damit er meldet statt still zu korrumpieren — dann die Zustandsfrage (§9 Regel 1) — dann die
>    Suche nach den anderen, denn **es gibt keine Liste, was sonst so ist**. Test vor Serverlauf, rot
>    gegen das alte Verhalten.
> 2. **Der Mehrspieler-Test hat keine einzige Messung geliefert** (§3). Kein Bericht, keine Kurve,
>    kein Kolben-Ergebnis. Die Frage, wofür das Paket gebaut wurde, ist unbeantwortet. Der Bericht
>    steht weiter aus; frag den Nutzer danach, aber warte nicht darauf.
>
> Frag mich, bevor du einen Server startest — beide wollen Port 25565.

---

## 1. Stand

| | |
|---|---|
| Build | **21.1.313-server-engine-stage-0** |
| Fork | `C:\Users\Admin\IdeaProjects\ServerEngine-NeoForge`, Branch `server-engine/stage-0`, HEAD `db178b946` |
| Companion | Worktree `tessera-phase-3-onboarding-158143`, Branch `claude/tessera-phase-3-onboarding-158143`, HEAD `f4d0752` |
| Fork remote | `github.com/EpicSkydex/Tessera-NeoForge-1.21.1` (privat) |
| Companion remote | `github.com/EpicSkydex/Tessera-Companion-1.21.1` (privat) |

Beide Repos sauber, alle Unit-Tests grün, 19 Call-Sites intakt, beide gepusht.

**Beide haben einen `post-commit`-Hook**, der automatisch pusht. Er liegt in `.git/hooks/` und wird
nicht mitversioniert — ein frischer Klon hat ihn nicht. `git remote add` und `git push` wurden in
dieser Sitzung teils vom Berechtigungs-Klassifizierer blockiert; wenn das wieder passiert, ist das
kein Fehler, sondern gib dem Nutzer den Befehl zum Selbstausführen.

**Der Companion-Default-Branch auf GitHub** zeigt eventuell noch auf `server-engine/stage-0` — dort
liegt der Mod **nicht** drin (zwei Commits alt, reine MDK-Boilerplate). Der Code ist auf dem
`claude/…-158143`-Branch. Der Nutzer wollte das umstellen; ungeprüft.

---

## 2. Der Blocker: `PoiManager` (§4n)

```
ArrayIndexOutOfBoundsException: Index -1 out of bounds for length 129
  at LongLinkedOpenHashSet.removeFirstLong
  at PoiManager$DistanceTracker.runAllUpdates
  at PoiManager.sectionsToVillage → ServerLevel.isCloseToVillage
  at MoveThroughVillageGoal.canUse → Mob.serverAiStep
  at RegionTickLoop$Buckets.lambda$runParallel$0     <- auf einem Region-Worker
```

Level-weiter, unsynchronisierter Prioritätsgraph, den gewöhnliche Mob-KI von jedem Thread aus
mutiert. Zwei Regionen mit dorfnahen Mobs zerstören ihn. **Steht in keiner der drei dokumentierten
Ausnahmen (ARCHITECTURE_HANDOVER §3), kommt in `tessera/` und `patches/` nicht vor.**

**Sofortposition: `-Dneoforge.tessera.parallel=false` auf jedem Server, auf dem Leute spielen.**

**Reparatur-Reihenfolge — Erkennung vor Behebung, wie im ganzen Projekt:**

1. Prüfung an der Fundstelle, damit es meldet statt still zu korrumpieren.
2. Dann die Zustandsfrage (§9 Regel 1): der POI-Graph ist level-weit *und* positionsbezogen. Er ist
   entweder partitionierbar wie der Tracker-Index oder muss wie die Inbox gepostet werden. Entwurf,
   kein Patch.
3. Dann die Suche nach den anderen. Jede level-weite veränderliche Struktur, die Mob-KI aus
   `serverAiStep` erreicht, ist ein Kandidat, **und es gibt keine Liste**.

Warum es nie auffiel: jede synthetische Last hier bestand aus **Kühen**, die kein
`MoveThroughVillageGoal` haben. Der 50-Minuten-ATM10-Lauf hatte einen Spieler.

### Wo man anfängt

| | |
|---|---|
| Die Assertion | `Tessera.ensureOwned(Level)` — `Tessera.java:593`, dazu die Überladungen `:647` (BlockPos) und `:658` (ChunkPos) |
| Die Fundstelle | `ServerLevel.sectionsToVillage` → `PoiManager.sectionsToVillage`. `patches/net/minecraft/server/level/ServerLevel.java.patch` existiert bereits, dort kommt die Prüfung hin |
| Der Worker-Pfad | `RegionTickLoop.java:513` ist die Zeile im Stacktrace — der Entity-Consumer im parallelen Bucket |
| Der Schutz | Neue Call-Sites in Vanilla-Klassen **vorher** in `ProtectedCallSite.ALL` eintragen (Companion, `guard/ProtectedCallSite.java`), siehe §1 |

**`ensureOwned(Level)` ohne Position ist wahrscheinlich die richtige Form** — die Frage ist nicht
„gehört mir dieser Block", sondern „darf dieser Thread level-weiten Zustand anfassen". Das ist eine
andere Frage als die, für die `ensureOwned(Level, BlockPos)` gebaut wurde, und der Unterschied ist
genau der Grund, warum der Defekt durchgerutscht ist. Vor dem Einbauen prüfen, was `ensureOwned(Level)`
heute tatsächlich zusichert.

### Was hier ausdrücklich nicht zu tun ist

- **Keine Sperre einbauen, bevor der Zähler steht.** Eine Sperre auf einem KI-Pfad, die nie gemessen
  wurde, ist die fünfzehnte Optimierung mit richtigem Symptom und unbekannter Zahl. Erst melden
  lassen, dann entscheiden.
- **Nicht `MoveThroughVillageGoal` abschalten.** Das repariert das Symptom bei einem von vielen
  Zugängen zum selben Graphen und verbirgt die anderen.
- **Nicht annehmen, es sei der einzige.** Punkt 3 der Reihenfolge ist die Suche, und sie ist der
  eigentliche Auftrag.

---

## 3. Der Mehrspieler-Test: als Messlauf ein Totalausfall, als Test ein Treffer

**Beides gilt gleichzeitig und beides muss stehenbleiben.**

**Es kam keine einzige Messung zurück.** Keine Konstellationstabelle, keine `parallelism`-Kurve über
die Spielerzahl, kein Gegenprobe-Wert mit allen Spielern nah beieinander, kein Kolben-Ergebnis, kein
Linux-Datenpunkt, kein ausgefüllter Bericht. **Die Frage, für die dieses ganze Paket gebaut wurde —
skaliert Tessera mit der Zahl getrennter Aktivitätszentren — ist danach exakt so unbeantwortet wie
davor.** Der Server ist gecrasht, bevor irgendetwas notiert werden konnte.

**Und derselbe Lauf hat den Blocker geliefert**, über zwei Crash-Reports statt über die Vorlage.
`PoiManager` (§2) wurde von diesem Testlauf gefunden und von keiner Messung in diesem Repository.

Wer daraus mitnimmt „solche Tests bringen nichts", zieht die falsche Lehre. Wer daraus mitnimmt „die
Mehrspieler-Zahlen liegen jetzt vor", ebenfalls. **Es liegt nichts vor außer einem Defekt** — und der
war mehr wert als die Zahlen es gewesen wären.

---

## 3a. Ausstehend: der Bericht des Kollegen

**Das ist eine offene Zusage, keine Nebensache.** Wenn der Bericht kommt, ist er zu lesen und gegen
die vorhandenen Messungen zu halten.

- Paket: `C:\Users\Admin\Desktop\TESSERA_MULTIPLAYER_TEST` (11 MB, versandfertig, einmal komplett
  durchgespielt: installiert, gebootet, 19 Call-Sites, wieder aufgeräumt).
- `MESSAUFTRAG.md` enthält den Auftrag und die **Berichtsvorlage**, `ANLEITUNG.md` das Aufsetzen,
  `PROMPT.txt` den Prompt für den Kollegen.
- `libraries/` ist bewusst **nicht** enthalten (Vanilla-Minecraft, Weitergabe an Dritte); `INSTALL.bat`
  lädt es von Mojang. `eula.txt` steht auf `false`, weil das die Entscheidung des Betreibers ist.

**Was der Kollege bereits geliefert hat, ohne den Bericht:** zwei Crash-Reports, aus denen der
`PoiManager`-Defekt stammt. Sein Aufbau: ATM10 7.2, **6 vCPUs**, Windows Server 2025, `-Xms16G -Xmx16G`
auf einer 20-GB-Maschine (Swap in Benutzung), 3 Spieler. Er hat das Paket in ein bestehendes
ATM10-Pack eingesetzt, nicht die mitgelieferte mod-freie Konfiguration benutzt.

**Was aus dem Bericht am meisten wert ist**, wenn er kommt:

- Die `parallelism`-Werte über die **Spielerzahl** — die Kurve, die dieses Projekt nicht hat.
- **Linux**, falls er dort gemessen hat. Siehe Abschnitt 6.
- Jede Verletzung mit Stacktrace. Es sind inzwischen **drei verschiedene Ursachen** hinter derselben
  Assertion bekannt (§4a Teleport, §4g Zustellpfad, §4m geplanter Block-Tick). Eine vierte wäre wertvoll.
- Kolbenmaschine über eine Regionsgrenze — der Punkt, der seit Projektbeginn offen ist.

---

## 4. Was in dieser Sitzung gebaut wurde

**Der Barrier ist keine Zahl mehr, sondern fünf.** `BARRIER_PUMP` (Chunk-Arbeit für blockierte
Worker), `BARRIER_PROBE` (fragen, nichts da), `BARRIER_SPIN`, `BARRIER_IDLE`, plus benannter Rest
(submit/scan/drain). Dazu `dispatchParallelism` (teilt durch den Barrier **ohne** das Pumpen) und
`pumpShare`. Jede Phase mit ihrem Zeugen gepaart.

**`QUEUE_WAIT` und `REGION_TASK`** — `submit()` bis Worker-Start, und die Task von Anfang bis Ende.
`REGION_TASK − ENTITIES` ist Arbeit, die die Entity-Phase nie meldet. `dispatchCost().verdict()`
sagt, welche Erklärung trägt — **und kann „keine von beiden" sagen**, was die erste Fassung nicht
konnte.

**Spin-then-park mit adaptivem Budget.** Kurze `onSpinWait`-Stöße, die an den Schleifenkopf
zurückkehren (damit weiter gepumpt wird — sonst Deadlock), begrenzt und dann Parken. Das Budget ist
das 1,5-fache der geglätteten langsamsten Region-Task, geklemmt auf [250 µs, 10 ms].
`-Dneoforge.tessera.barrierSpinNanos=0` stellt das Vorher-Verhalten exakt her.

**Harness in `scratchpad/`** (eingecheckt): `barrier_probe.py`, `crossover.py`, `movement_probe.py`,
`spin_ab.py` (A/B, das sich verweigert, wenn die Last nicht gleich war), `afk_voyage.py`,
`poll_voyage.py`, `flyer.py`.

---

## 5. Die Messungen

**Der Fund des Tages, vor dem POI-Defekt:** `LockSupport.parkNanos(50_000)` kehrt unter Windows nach
dem Scheduling-Quantum zurück, nicht nach 50 µs — gemessen bei **14 730 µs** gegen 641 µs
Region-Arbeit. Ein Park pro Barrier. Dreißig Prozent eines Tickbudgets, verschlafen.

| | |
|---|---|
| A/B Spin, Cleanroom, Last gleich geprüft | barrier **35 352,7 → 2 772,6 ms** (−92,2 %), Parks 2 402 → 81, `parallelism` 0,09 → 1,07, Kosten 1,2 % eines Kerns |
| Adaptives Budget, zwei Welten | Cleanroom **0,84 ms** / ATM10 **3,06 ms**, selbst gewählt, 100 % bzw. 99 % ohne Park |
| Crossover neu | **1,00 bei 296 µs** (kleinste messbare Last), Maximum **2,36** bei drei Regionen — kein Schnittpunkt mehr |
| ATM10, 50 min, 56 640 Blöcke | `parallelism` **1,84** gegen `dispatchParallelism` **2,44**, `pumpShare` 24,6 % |
| Tracker-Shadow, zwei Spieler | **966 508 Vergleiche, 0 Divergenzen**, 4 Splits, 0 Defekte |
| Ownership, ATM10 in Bewegung | 536 177 980 Owned reads, 3 Misses, **1 Verletzung von 36 620 678 Checks** |

**Der adaptive Dispatcher („Turbolader/Kompressor") wurde entworfen und ungebaut zurückgezogen** —
er hätte einen 14,7-ms-Park kompensiert, kein Dispatch-Problem. Steht in §4j durchgestrichen statt
gelöscht.

---

## 6. Offen, in dieser Reihenfolge

1. **`PoiManager` beheben** (§2, §4n) — **das ist der Auftrag.** Alles andere in dieser Liste ist
   nachgeordnet, weil die Engine ohne diesen Fix auf keinem echten Server laufen darf und jede
   Verbesserung an ihr damit theoretisch bleibt.
2. **Die Mehrspieler-Frage ist unbeantwortet** (§3). Der Test lieferte keine Messung. Wenn der
   Bericht kommt: lesen. Wenn nicht: der Lauf muss irgendwann wiederholt werden — nach dem Fix, sonst
   crasht er wieder an derselben Stelle.
3. **Linux.** Tessera lief dort **nie**. `parkNanos` ist dort typischerweise zwei Größenordnungen
   genauer, also ist die größte Verbesserung dieser Sitzung womöglich ein Windows-Pflaster. Das würde
   die Zahlen nicht entwerten, aber ihren Geltungsbereich scharf beschneiden.
4. **Die nicht-monotone Kurve** über 609 µs — `parallelism` fällt von 2,36 auf 1,75. Ungeklärt,
   Verdacht auf Regions-Ungleichgewicht, **als Verdacht aufgeschrieben**.
5. **Kolbenmaschine über eine Regionsgrenze** — weiter ungetestet. Vier Layouts per RCON gebaut,
   keines ist geflogen. Braucht jemanden am Client.
6. **Alles vor heute** ging durch den 14,7-ms-Park: nicht falsch, aber um einen unbekannten Betrag
   zu pessimistisch. Das schließt die ATM10-Zahlen ein.

---

## 7. Was ich in dieser Sitzung falsch hatte

Gehört hierher, weil der nächste Chat sonst dieselben Fehler wiederholt.

- **Die 1-ms-Spin-Konstante war am Cleanroom kalibriert** und fing auf ATM10 **1 Barrier von 4 201**.
  Eine Konstante aus einer einzigen vermessenen Welt, ausgeliefert, als beschriebe sie die Engine.
- **Ich habe den VPS-Crash dem Spin zugeschrieben.** Falsch — es war `PoiManager`. Ich nahm die
  naheliegendste Erklärung (meine neueste Änderung), statt auf die zweite Crash-Datei zu warten.
- **Der Pump-Zeuge verglich verschiedene Uhren** (seit Reset gegen seit Boot) und meldete 60 133
  Abweichung auf einem fehlerfreien Lauf.
- **`movement_probe` prüfte `max` statt `min`** und ließ einen Lauf durch, in dem einer von zwei
  Spielern 3 Blöcke weit kam.
- **`verdict()` kürte immer einen Sieger**, auch wenn beide Kandidaten 1 % erklärten.
- **`afk_voyage` meldete 37 findings für ein Ereignis** (Pegel statt Ereignis geprüft).
- **Die Harness-Parser meldeten Nullen**, als das Panel um den Spin wuchs. Sie werfen jetzt.

Alle behoben, alle mit Test oder Kommentar festgenagelt.

---

## 8. Umgebungen

| | |
|---|---|
| Cleanroom (mod-frei) | `C:\Users\Admin\IdeaProjects\ServerEngine-Cleanroom`, RCON **25576**/`loadrun`, Engine von Hand installieren |
| ATM10-Sandbox | `C:\Users\Admin\Desktop\TESSERA_TEST_ENV`, RCON **25575**/`HelloWorld`, `sync_test_env.bat` im Fork-Root |
| Versandpaket | `C:\Users\Admin\Desktop\TESSERA_MULTIPLAYER_TEST`, RCON 25575/`tessera` |

**Beide Server wollen Port 25565 — immer nur einen laufen lassen.**
Harness liest Port und Passwort aus `server.properties` der Umgebung in `TESSERA_SERVER`.

Build braucht **JDK 21**: `export JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-21.0.9.10-hotspot"`.
Reihenfolge: `applyAllFormatting` → `:neoforge:genPatches` → `:tests:junitTest` → `:neoforge:installerJar`.
**Einzeln aufrufen** — `applyAllFormatting` und `genPatches` zusammen scheitern an einer
Gradle-Abhängigkeitsprüfung.

### Fallen, die diese Sitzung gekostet haben

- **`latest.log` beim Neustart**: enthält kurz noch den vorigen Lauf. Eine Warteschleife auf
  `grep "RCON running"` trifft sofort — auf den falschen Lauf. **Auf den Port warten, nicht auf Text.**
- **Python puffert stdout**, wenn es in eine Datei geht. `python -u`, sonst ist ein 50-Minuten-Lauf
  49 Minuten lang eine Blackbox.
- **f-Strings vertragen keine Backslashes** in Python 3.11 — Regexe vorher auswerten.
- **`cmd /c` findet Skripte im Arbeitsverzeichnis nur mit `.\`** — betrifft `sync_test_env.bat` und
  `INSTALL.bat`.
- **`sync_test_env.bat` über PowerShell aufrufen**, über Bash hängt es.
- **Der Companion-Worktree ist hartcodiert** in `sync_test_env.bat`. Diese Sitzung startete in einem
  *stale* Worktree (`…-1d2bd3`), der den Mod gar nicht enthielt. Immer prüfen, wo der Code liegt.

---

## 9. Arbeitsweise

Unverändert aus HANDOVER_PHASE_3 §9, plus was heute dazukam:

1. **Natur des Zustands zuerst entscheiden** — sie bestimmt den Mechanismus.
2. **Test vor Serverlauf, und prüfen, dass er gegen das ALTE Verhalten rot wird.**
3. **Jeden Zähler mit dem Zähler paaren, der beweist, dass er bedeutet, was sein Name sagt** — und
   **auf derselben Uhr**. Das war heute ein eigener Defekt.
4. **Vor jeder Messung prüfen, dass die Last existiert, und danach nochmal.**
5. **Eine Konstante aus einer Welt beschreibt eine Welt.** Wer einen Schwellwert setzt, misst zwei
   Umgebungen oder leitet ihn aus der Last ab.
6. **Ein Prüfer muss verlieren können.** `verdict()` und das A/B verweigern sich jetzt; beide taten
   es beim ersten Einsatz zu Recht.
7. Vanilla-`INVOKE`s in Methodenrümpfen nie entfernen (§1); neue Call-Sites in vanilla-Klassen
   vorher in `ProtectedCallSite`.
