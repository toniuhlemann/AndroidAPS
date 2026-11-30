# FUSE 2 for AndroidAPS 4.0

**FUSE** — *Full-loop Unannounced-disturbance Safety & Exposure Controller* — is an insulin-dosing algorithm that runs as an
APS plugin inside [AndroidAPS](https://github.com/nightscout/AndroidAPS) (AAPS). This branch, `4.0.0.0+fuse2.0.0-toni`,
is FUSE 2 on top of AAPS 4.0.

> [!CAUTION]
> **Personal research software. Not a supported AAPS variant, not a release, not a medical device.**
>
> FUSE has controlled a real insulin pump since 15.08.2026 — for **one person (its author)**, on **one pump model**
> (Medtrum Nano), with **one CGM**. There is no second user, no independent review and no clinical evaluation.
> "In daily use" describes risk exposure, not maturity.
>
> Do not build, install or use this to make treatment decisions unless you own this fork, understand the code and accept
> the risk. Every pump model that is not explicitly allowed in the source is blocked.

**Deutsch:** Eine Kurzfassung auf Deutsch steht [am Ende dieser Seite](#deutsche-kurzfassung).

---

## FUSE in one minute

- **What it is.** FUSE replaces the dosing algorithm in AAPS — the part that normally runs OpenAPS SMB or autoISF. AAPS
  still owns the pump, the CGM, the command queue and its own safety constraints.
- **What it decides.** Every minute FUSE decides **how many units** of insulin to give — as a small bolus (SMB) or with a
  temporary basal rate. It does not tune a sensitivity factor and let a dose fall out of it.
- **What it counts.** FUSE keeps its own books. Every unit it asked for is counted until AAPS shows it as insulin on board
  (IOB). Insulin that is still on its way already counts against the next decision.
- **What it needs.** A CGM value **every minute**. The whole design is built on one-minute steps.
- **What it does not need.** No carb entries and no meal bolus. For meals there is one button that says *"a meal is
  starting"* — not how big it is.
- **How it fails.** When an input is missing or unclear, FUSE gives **no new insulin** and the profile basal keeps
  running. Missing information never becomes permission.

## What the name means

| Letter | Word | Meaning |
|---|---|---|
| F | **Full-loop** | Meals do not have to be announced with carbs or a bolus. |
| U | **Unannounced disturbance** | FUSE estimates one number: how fast *something other than the known insulin* pushes glucose up or down — a meal, stress, an infection, a bad infusion site or sensor drift. It does not try to name the cause. |
| S | **Safety** | Signal checks, a pessimistic forecast, deadbands and a pump allowlist are hard rules, not hints. |
| E | **Exposure** | Every decision is limited and booked in insulin units — from the proposal to the pump and back. |
| — | **Controller** | FUSE produces the real AAPS dosing result. It is not a viewer and not a shadow model. |

The everyday word fits too: FUSE *fuses* signal, profile, insulin action and the meal button into one decision — and,
like an electrical fuse, it cuts off when a safety condition cannot be shown.

## One cycle, step by step

```mermaid
flowchart LR
    A["1 Measure<br/>one CGM value per minute"] --> B["2 Understand<br/>usable? rising? falling? low?"]
    B --> C["3 Forecast<br/>glucose curves, incl. a pessimistic one"]
    C --> D["4 Decide<br/>how many units are needed"]
    D --> E["5 Check<br/>every limit on the final number"]
    E --> F["6 Deliver<br/>through AAPS, written down first"]
    F --> G["7 Count<br/>until it shows up as IOB"]
    G -.-> D
```

1. **Measure.** FUSE reads the CGM value and smooths it with a *causal* filter — it uses only past values, so it could
   run in real time. Gaps, stale values and sensor jumps are named states. They never turn into a harmless-looking number.
2. **Understand.** A small state machine tracks whether glucose is quiet, rising, turning or low. The quality of the
   input is tracked separately, so "rising" and "bad input" can never hide each other.
3. **Forecast.** FUSE predicts glucose minute by minute, from the profile, the insulin on board and the estimated
   disturbance. There is always a *pessimistic* curve, and **every safety check reads the pessimistic curve**.
4. **Decide.** From the forecast FUSE computes the remaining need in units ("demand").
5. **Check.** The amount must pass every limit that applies (see [Safety](#safety-the-rules-that-always-apply)). The
   limit that actually cut the amount is saved by name.
6. **Deliver.** FUSE hands a normal AAPS result to the loop. The amount is written to FUSE's own ledger **before** it
   leaves.
7. **Count.** Until AAPS shows the delivery as IOB, the amount stays on FUSE's books.

A later step may only make the amount **smaller**, never larger. The few documented exceptions need an explicit human
statement (the meal button) or demand that is already proven — and they are still bound by the final limits.

## How FUSE gives insulin

| Way | What it does | Default |
|---|---|---|
| **SMB** (fast) | Small boluses, at most one per minute, sized to the remaining need. The main way FUSE corrects. | on (follows the AAPS SMB switch) |
| **Profile basal** | Always runs, unless FUSE has a protective reason to stop it. | on |
| **Protective zero** | A zero temp basal — only when glucose is measured low, or falling while more bolus insulin is on board than the distance to the safety floor needs. When the reason is gone, FUSE returns to profile basal. | on |
| **Slow correction channel** | A **positive** temp basal, like the high temp in autoISF: basal + 2 × remaining need, in 30-minute blocks, in steps of 0.25 × profile basal, up to *factor × profile basal* (factor 1.2–10; optional own, smaller factor at night with its own hours, factory 22:00–06:00). It runs next to SMBs and may continue when the guard or other model limits block SMBs — so a real need is not left without insulin. maxIOB limits SMB and temp basal together. It stops on a clear fall, below *threshold − 20 mg/dl*, on a protective zero and inside the night or rebound deadband. | off (switch) |
| **Liveness channel** | Makes demand that the main path already sees deliverable in small steps when the pessimistic checks starve it. Merged as `max(normal, liveness)`, never added. | off (switch) |
| **Onset channel** | An early, limited response at the start of a rise that nobody announced (envelope 1.5 U). Off while a meal account runs. | on |
| **Zero latch / partial basal** | Hold a protective zero through a fall, then return to profile basal in partial steps. | off (switches) |
| **Basal withdrawal** (meal balance) | After a bolus-calculator meal: a **lower** temp basal for 30 minutes when the meal balance shows more insulin than the meal still needs and the rise is over. Each command takes at most this excess and never goes below one pump step — a real zero stays the protective zero. See *Bolus-calculator meals* below. | on (part of the meal balance) |

## Meals: one button

The meal button sits on the AAPS main screen (while FUSE is the active APS) and in the FUSE tab. Pressing it is a
**statement by a human**: *a meal is starting now*. It creates no carbs, no COB and no meal size.

**The dialog offers three choices.** Each button shows the amount that goes out at once at most (the initial portion,
with stable glucose):

- **"Mahlzeit"** (*meal*) — opens an **expectation account** for this meal (see below). Only offered when the account
  is set up.
- **"Snack"** — the same account, but the budget uses the smaller *snack scale* (setting *Skalierer bei Snack*, factory
  1.0). A snack never books more than a meal.
- **"Nur Marker · 0 U"** (*marker only*) — declares the meal with a budget of zero: nothing goes out at the press.
  Useful for uncertain, slow or fat-rich meals. In this window the liveness channel stays on (with the meal limits),
  so FUSE reacts when glucose rises; its own threshold is the setting *Druck-Schwelle Nur Marker* (0 = day/night
  threshold). A low earlier in the window does not hold the channel back afterwards (the rebound window does not
  block a meal); a measured low, a predicted low and falling glucose still stop it. With "Mahlzeit", "Snack" and a
  bolus-wizard meal the channel stays off in the window, because the account doses there.

The dialog is compact (29 November 2026). On top stand only the lines that must be seen at once, in the error colour: a
measured low, manual insulin of the last hour, an evidence window that runs out. One line above the buttons always
names the budget. The sentences that explain the buttons open with *Erklärung*. The input is as before: the number
can be typed, stepped with −/+ or added with the quick add buttons.

**What a press changes.** For the meal authorization (default **120 minutes**) each cycle runs in the **MEAL** dosing
profile with a larger exposure limit, and the rebound window after a low no longer blocks meal dosing. Afterwards FUSE
falls back to the normal **CORRECTION** profile on its own. A second press within 90 minutes withdraws the marker (with a
10-second undo). Insulin that was already given is never taken back.

### The expectation account (new in FUSE 2)

You describe your typical meal once, as an **expectation curve**: how much insulin effect a meal usually needs by 30, 60,
90 and 120 minutes (cumulative, in units). With this curve set:

1. **A budget is booked once, at the press.** It comes from the curve and the insulin model, and it is capped. It is
   only used up, never refilled, and never an obligation to deliver. Only a bigger meal can add a top-up (point 7).
2. **A first part may flow at once** (the *initial portion*) — but only if glucose is above a stability limit, not
   falling fast and not low.
3. **The rest follows as the meal shows itself.** Each cycle the demand is the measured part plus the expected part from
   the curve. Portions have their own limits per cycle and per period.
4. **The expectation is only corrected downwards.** From 20 minutes on, FUSE compares what it sees with what the curve
   expected and scales down, never up. If nothing has shown by 30 minutes, the rest is frozen until the meal appears or
   glucose rises.
5. **A low pauses the expectation.** After a measured low during the meal, the expected part stops until the low is
   over and the release is reached again (stable glucose, or rising glucose). Then the account goes on by itself, as
   before the low: no button, no new budget, no second initial portion.
6. **Rising glucose gets insulin.** When glucose rises by at least 1 mg/dl per minute in two readings in a row (above
   the stability limit and above the setting *Mahlzeit steigt ab* — "meal rises from", 0 = the stability limit — and
   no low), the next portions come from the remaining budget without waiting for the stability stretch, and the tail
   check does not block them (switch G2, as for the initial portion). The guard still checks each of them, with the
   announced meal counted in (as with G3). A measured low, a measured fall risk, maxIOB and the portion limits still
   stop them. When glucose stops rising, all checks apply again. A bounce after a
   fall below the set level is not a rising meal.
7. **A bigger meal can get a top-up.** If the meal shows more effect than the curve expected, the account may give this
   excess on top of the budget, at most the set share of the budget (*Nachschlag*, 0 = off, the factory setting). It
   only raises the limit: demand, checks and portion limits still decide what flows. Lowering the setting takes effect
   at once, raising it from the next press.
8. **The account ends with the authorization.** Unused budget is never given.

Without a valid curve (the factory state) the button still declares the meal, but FUSE doses as without a marker
("fallback"). The button and the FUSE tab show this.

**A scaler per time of day (new in November 2026, off by default).** The budget is the early need of the curve times a
scaler. Three optional scalers — breakfast, midday, evening — replace the general scaler for a press of *Mahlzeit* in
their window (0 = not set, then the general scaler applies).

- The windows go by the time of the press: breakfast from 04:00, then the two set times *Mittag beginnt* and *Abend
  beginnt* (factory 10:30 and 15:00). The evening runs through the night until 04:00.
- The scaler is replaced as a whole. It changes the budget and with it the **initial portion**, not only the later
  portions. The budget maximum still caps it, and the scaler "after a low" never becomes larger than it.
- *Snack* still books at most as much as a meal of that time of day. *Nur Marker* and bolus-calculator meals are not
  touched.
- The account keeps the scaler of the press. A later change of the setting or a restart does not move a running meal.
- The times must rise (04:00, midday, evening). If they do not while a scaler is set, the early supply is off and the
  settings show the reason — never a silent fall back to the general scaler.

**Carbs and absorption time at the button (new in November 2026).** The dialog has two optional numbers for the
choice *Mahlzeit*, with the controls of the carbs dialog: the net carbs of the meal in grams (a number field with −/+
and the same quick add buttons) and its absorption time in half hours. They are meant for values from a food app.
0 leaves everything as it was, and each value works alone.

- **Carbs set the height and the amount.** The end value of the curve becomes carbs / carb ratio (scaler = carbs insulin
  divided by the curve end, at most 2) — the same calculation as for a bolus-calculator meal. For this meal it replaces
  the scaler of the settings. The **budget is the meal amount itself** (carbs / carb ratio, at most the budget maximum):
  on the announcement alone the account never gives more than the meal needs. Carbs that are covered do not release
  insulin again later. More insulin only comes from what is measured (the measured part, the normal need, the top-up) —
  so carbs / carb ratio is no limit for later corrections. The carb ratio is the one of the profile at the time of the
  press.
- **The absorption time sets the course.** It counts from eating to the end of the uptake, and the course reaches the
  whole announced meal exactly then. The curve of this meal keeps its shape and its start; only its time axis is
  stretched or squeezed so that its end (120 minutes as set) lands on the absorption time (counted between 1 and 5
  hours). There is no start delay. A fast meal is expected earlier, a slow meal over a longer time, and then the
  expectation runs past minute 120. The meal window of this meal is the absorption time (at least 120, at most 300
  minutes) instead of the setting *Mahlzeitfenster*.
- **The initial portion is calculated, not capped.** It is the set share of the early need of this course, at most the
  meal amount. For a meal with input the guard and the late-effect check test it together with the announced course of
  this meal, so insulin on board, the new amount and the meal each count once. Without input the initial portion is
  lifted as before. Further portions count the meal only as far as the measurement confirms it.
- With an absorption time but no carbs the height stays the one of the settings, and the budget is the smaller early
  need of the two courses (the set curve and the stretched curve).
- **What it is not.** This is a model for the timing of the carb effect. It is not a model for extra insulin need from
  fat and protein; such need is still found from the measured course. Without input the curve runs as set and reaches
  the whole meal at minute 120.
- The button shows the amount for this meal before the press, and a line names the budget and the window. The rows
  keep each value in its range (up to 300 g, up to 5 hours). A number that is still being typed is taken over first; if
  that changes the input, the press does nothing, so a press counts only for what the dialog showed. If FUSE cannot
  book the input (no carb ratio in the profile), *Mahlzeit* is blocked and the line says so.
- **The carbs go into the treatment list (new on 26 November 2026).** *Mahlzeit* with carbs writes a normal carbs entry
  at the time of the press, without a duration, with the absorption time in its note. It shows in the treatment list, in
  COB on the main screen and in Nightscout. FUSE does not count it twice: FUSE doses without COB, and it reads carbs
  entries only as the eCarbs of a bolus-calculator meal, which always have a duration. The AAPS bolus calculator counts
  it as COB when its COB box is ticked, like any carbs entry. The note does not change how AAPS lets COB go down. When
  the meal is taken back within 15 minutes of the press, it was a mistake and the entry goes with it; later the carbs
  were eaten and the entry stays. A new meal never touches the entry of an earlier one.
- *Snack*, *Nur Marker* and bolus-calculator meals take no input. The account keeps the values of the press, also over
  a restart. The trail records them (`markerCarbsG`, `markerCarbsInsulinU`, `markerAbsorptionMin`, and in the account
  `curveStretch` and `byInput`).
- **The two numbers can come from a photo (new on 29 November 2026, factory off).** With the switch *Mahlzeit aus Foto*
  the dialog has a button *Foto*. It opens the photo estimate of the companion viewer app. The viewer takes the photos,
  asks its model and compares with its own food library: products with their label values, weighed reference meals, and
  dishes as the measure. The amount always comes from the photos. Back come the carbs, the absorption time, a short name
  and the id of the scan - no photo. FUSE checks the values and puts them into the two fields. They can be changed, and
  only the press on *Mahlzeit* announces the meal: the hand-over itself doses nothing. A result counts for 15 minutes
  and for one press. The id of the scan stays with the marker and goes into the trail (`markerScanId`), so the viewer
  can later compare the meal with its scan. The estimate is opened as an activity of the viewer package and answers
  only to that call.
- **The other way round: from the viewer into the dialog (new on 30 November 2026).** A meal estimated in the viewer
  on its own has a button there that opens AAPS with the meal dialog, the two fields filled. The viewer starts a small
  entry of FUSE for a result; Android names the calling app only to such a start, and FUSE takes values from the
  viewer package only - the same trust as the button *Foto*. The same switch *Mahlzeit aus Foto*, the same checks and
  the same 15 minutes apply, and again only the press on *Mahlzeit* announces the meal. When the dialog cannot open
  (a meal is running, the switch is off), a line on the main screen says why.

### Bolus-calculator meals: the joint meal balance (new in November 2026)

With the switch *Bolusrechner-Mahlzeiten anrechnen (HCL)* (factory off), a bolus from the AAPS bolus calculator with
carbs is an announced meal. Such a meal now also gets a **joint balance G**, with or without eCarbs. The balance has no
switch of its own; without a calculator meal FUSE computes as before.

- **G = (BG − target + max(announced rest × ISF, r × τ)) / ISF − (IOB + transport).** The announced rest is the rest
  of the calculator carbs along the expectation curve plus the rest of the eCarbs. The measured continuation r × τ keeps
  G open when a meal is bigger than announced, so the reported meal size is never a fixed upper limit.
- **eCarbs.** The *cake* and *pizza* buttons of the calculator enter part of the carbs as eCarbs without insulin. FUSE
  reads only these entries (carb entries with a duration, near the calculator meal) and counts each part like COB from
  its own time on. A part that is not absorbed in time stops counting, and when the eCarbs do not show, their weight
  falls with the observation.
- **SMB and slow channel together.** The SMB gets at most G minus the planned channel rest; the channel gets G as its
  gap. Both may still run next to each other.
- **Basal withdrawal** when G is below zero and the rise is over (see the table above). G stays active after the
  account window as long as insulin of the meal still acts.
- **Overlapping meals.** A new calculator meal takes over the running eCarbs of the earlier one, with their origin and
  the absorption already booked, so their rest is neither lost nor counted twice.
- **Restart safe.** The balance lives in the ledger. The ledger keeps its schema version; the new fields are additive.

Known limits: on very fast absorption the insulin can still come before a later meal part, so a low later is possible;
G costs some time above range; the withdrawal acts only after the rise.

**Manual boluses and typed carbs.** A manual bolus counts in IOB and therefore in every limit, but it does not open a
meal. Typed carbs create no FUSE state, except the eCarbs of a bolus-calculator meal (above). The meal dialog warns
about a manual bolus in the last 60 minutes.

## Safety: the rules that always apply

**Never create permission from missing information.** When the signal, the books or the pump state are unclear, FUSE
gives no new insulin. The profile basal keeps running — "fail closed" does not mean the pump stops.

| Rule | In plain words | Default |
|---|---|---|
| **Guard floor** | The pessimistic curve must not fall below this level, otherwise no SMB. | 70 mg/dl |
| **Tail check** | Looks to the end of insulin action, not only at the next half hour. | off (switch) |
| **Exposure limit** | A final check on every amount: `min(iobTH, maxIOB, profile limit)` minus insulin already on board and on its way. | CORRECTION 3.0 U · MEAL 7.0 U |
| **Demand ratio cap** | One cycle may give only a part of the computed need. | CORRECTION 0.20 · MEAL 0.35 |
| **capIOB** | The limits read `max(net IOB, bolus IOB)`. Withheld basal therefore never creates room for an SMB. | always |
| **maxIOB** | The AAPS maxIOB is respected and shared by SMB and temp basal. | AAPS setting |
| **Night deadband** | At night FUSE does not chase small deviations below *target + band*. | 45 mg/dl, 23:00–07:00 |
| **Rebound deadband** | After a low (glucose under 75 mg/dl) FUSE does not chase the recovery below *target + band*. | 25 mg/dl for 45 min |
| **Correction deadband** | Outside a declared meal the normal path gives no SMB below *target + band*, at any time of day. The largest of the night, rebound and correction band counts. The liveness channel and the slow channel are not touched. | 0 = off |
| **AAPS SMB switch** | If SMB is switched off in AAPS, FUSE gives no SMB either. | AAPS setting |
| **Ledger and publication gate** | An amount leaves FUSE only after it is safely written down. Insulin on its way counts as given. Only an SMB that is proven never sent is released from the books — never just because time passed. | always |
| **Pump allowlist** | FUSE doses only on VirtualPump (development) and the Medtrum Nano. Every other pump is blocked. | always |
| **Patch epoch** | Every new patch starts a new epoch, so deliveries from an old and a new patch never mix. Unknown epoch: no SMB. | always |

The deadbands exist to stop FUSE from chasing *unannounced* small deviations. A declared meal lifts the night band for
its first phase, and measured, still unpaid rise after a meal declaration ("evidence credit") can lift both bands. The
correction deadband (new in November 2026) has no such exception: it holds whenever no meal is authorized.

## What you see

- **The meal button** on the main screen and in the FUSE tab.
- **The main graph:** each BG point in the colour of what FUSE did in that cycle (SMB free, guard, another stop,
  protective zero basal, correction channel; a low stays red), the slow correction channel as a band with factor,
  delivered insulin and end reason, SMB triangles in the colour of their source (meal account, normal path, other)
  with the sum per run, and a strip above the basal for protective zero and channel. Press and hold shows the state,
  the binding limit and the demand of that cycle; a small *Legende* button explains the colours. Its first row is a
  switch: the BG points in the colour of the FUSE state, or plainly in the colour of their range (green, yellow above,
  red below) - the bands, triangles and sums stay in both views. Display only; all FUSE layers can be switched off in
  the FUSE settings (*Anzeige und Diagnose*).
- **The FUSE chip** (new in November 2026) on the main screen, under the row with the BG value. Closed it shows the
  state of the last cycle in the colour of the BG points, and up to four pinned values. A tap opens nine tiles in the
  order of the dosing chain — disturbance r, demand, SMB share, SMB, the limit that holds the SMB back (or *frei*),
  slow channel — then guard margin, late-effect margin (*Spätwirkung*) and the meal (the rest of the account, or the
  balance G of a bolus-calculator meal). A margin at its lower stop reads *zu*, not a number: the stop also stands for
  a check that blocks without a known depth. On the closed chip the account shows its amount while it gives and its
  state (paused, waiting, locked ...) while it does not. A tap on a tile pins it to the closed chip; a long press opens
  the FUSE tab. When the last
  cycle is older than ten minutes the chip is greyed out and names its age. It took the place of the insulinReq chip
  beside IOB and COB. While a meal account gives its portions the normal path often stops at the guard, and the
  decision then calculates no demand. The chip and the press-and-hold pill of the main graph show the demand of the
  account in such a cycle, marked *aus dem Konto*. Display only: every value is read from the cycle, nothing is
  calculated a second time.
- **The FUSE tab:** state, signal, decision, a coloured SMB status (free, or stopped with a named reason), the limit that
  bound, meal and evidence status, budget and profile — and a full settings report under *technical details*.
- **The trail:** one JSON line per cycle in `Documents/aapsLogs/fuse_state_history.jsonl` — signal, state, forecasts,
  amount, every limit, the ledger, the pump verdict, the build and the rule set. A question like *"why did it give
  exactly this amount in that minute?"* is answered from this file. It rotates at 32 MB and keeps about 30 days. FUSE contains no network
  code; the trail stays on the phone.

### The settings menu (new in November 2026)

The settings are sorted by what you want to change, not by the parts of the controller, and they are pages, not one
long list. The start page shows five groups and a search field. A group opens a page with its sections, and a section
opens a page with its values. Every page shows its title and the way to it in the top bar (*FUSE › Mahlzeiten*), and
back leads to the page before, at the place it was left. A value is one row: its name left, its value right, with at
most one computed line below; a tap opens the input with the explanation. The search looks through the names and the
explanations of all FUSE pages and values, opens the page of a hit and brings the value into view.

| Group | Sections |
|---|---|
| **Mahlzeiten** (meals) | *Menge* (curve, scales, budget) · *Ablauf* (first portion, further portions, meal window) · *Besondere Situationen* (snack, start in a low, bolus calculator, early rise, marker only) · *Erweitert* |
| **Korrekturen** (corrections) | *Normalweg (SMB)* · *Druck-Kanal* · *Langsamer Kanal* · *Erweitert* |
| **Schutz und Insulingrenzen** (protection and limits) | *Insulingrenzen* · *Vorhergesagte Tiefs* · *Basal-Abschaltung und Rückkehr* · *Nach einem gemessenen Tief* · *Erweitert* |
| **Signal und Prognose** | *Modellwerte* |
| **Anzeige und Diagnose** | *Anzeige und Beobachter* · *Wartung* (the ledger actions, clearly apart) |

Four rules hold. Every value has one place, and a note points to it where a second place would be natural. Advanced
values stay with their topic on a page of their own, set apart at the end of the page of their group.
One word is used for one thing. The first line of each explanation says where the value applies. A value with a new
name gives its old title at the end of its explanation (*Bisher: …*), so the search still finds it. Keys, values,
defaults and dosing did not change.

Some names in the menu differ from the names in the code and in this text: *Druck-Kanal* is the liveness channel,
*Langsamer Kanal* is the slow correction channel, *Spätwirkungs-Prüfung* is the tail guard (the FUSE tab still says
*Schwanz*), *Mahlzeit-Versorgung* is the expectation account with its early supply, and *Mahlzeitfenster* is the time the
meal power runs. The settings report in the FUSE tab uses the same sections in the same order.

### Warnings that only tell (new in November 2026)

None of these gives insulin or holds it back. They only say what the fork sees. A text that begins with
*Fork-Diagnose* is the fork's own reading of raw values — not a state or an alarm that the pump or AAPS reports.
A warning without sound shows as the bell on the main screen and in the notification list.

| Warning | When | How |
|---|---|---|
| **Insulin has no effect** | The glucose has been rising for about an hour although the model expects a clear fall from the insulin on board. After a meal marker the rule waits one hour. | Alarm with sound |
| **FUSE does not calculate** | Every cycle ends without input while the glucose is high or rising — for example after a sensor pause, while the signal matures. FUSE gives nothing but the basal in that time. | First visible without sound, later with sound |
| **Plunger stands** *(Medtrum)* | The pump reports delivery, but the measured plunger of the patch does not follow: no insulin leaves the reservoir. The pump itself reports a patch fault hours later, or never at the end of a reservoir. | Alarm with sound and a reminder |
| **Plunger moves too short** *(Medtrum)* | The plunger moves, but clearly less far than the reported delivery asks for. Probably less insulin was given than the pump counts and AAPS books as IOB. | Hint without sound |
| **Rise with a short plunger** | The glucose rises against the insulin on board for some minutes, and the pump says its plunger moves too short. Each sign alone is weak; together they point at the patch. | Warning without sound |
| **Unknown signal** *(Medtrum)* | The pump sends an alarm bit or a status code that the driver has no name for. | Notice without sound |

The Medtrum page shows one block **Fork-Diagnose** under the rows of the pump: the plunger travel in steps per unit
and as a share of the usual travel, the raw alarm bits, an unknown status code, and the last alarm entry of the pump
history. Background: the patch sends the measured position of its plunger with every status message, and the
upstream driver does not use it. The reservoir value of the pump is only counted. A plunger that stands proves that
nothing is delivered. A plunger that moves proves only that insulin left the reservoir — not that it works in the body.

## Architecture

```mermaid
flowchart TD
    subgraph AAPS["AndroidAPS 4.0"]
        L["Loop"]
        Q["Constraints, queue, pump driver"]
        U["Main screen: meal button"]
    end
    subgraph PLUGIN["fuse/plugin — AAPS adapter (Android)"]
        R["FuseCycleRunner<br/>one cycle per CGM value"]
        T["FuseTbrTranslator<br/>SMB, temp basal, slow channel"]
        G["Ledger and publication gate"]
        X["Trail export"]
        V["FUSE tab and settings"]
        PG["Pump gate"]
    end
    subgraph CORE["fuse/core — dosing logic (pure Kotlin)"]
        S["Signal<br/>causal 1-min filter"]
        O["Observer<br/>state machine"]
        F["Forecast<br/>TrajectoryCore"]
        C["Controller<br/>FuseController"]
        E["Expectation account"]
        LT["Limits<br/>low-threat gate, deadbands, exposure"]
        SC["Slow correction channel"]
    end
    L --> R
    U --> R
    PG --> R
    R --> S --> O --> F --> C
    E --> C
    C --> LT --> T
    SC --> T
    T --> G --> Q
    R --> X
    R --> V
```

**Two modules.**

- [`fuse/core`](fuse/core) holds the whole dosing logic in pure Kotlin — no Android and no AAPS types. All of it can be
  tested on a normal JVM.
- [`fuse/plugin`](fuse/plugin) connects that logic to AAPS: it reads the cycle data, runs the core, turns the result into
  an SMB and/or a temp basal, keeps the ledger, writes the trail and shows the UI.

**Key places in the source.**

| File | Role |
|---|---|
| [`FuseCycleRunner.kt`](fuse/plugin/src/main/kotlin/app/aaps/fuse/plugin/FuseCycleRunner.kt) | One complete cycle, in a fixed order |
| [`FuseController.kt`](fuse/core/src/main/kotlin/app/aaps/fuse/core/controller/FuseController.kt) | Demand, limits, the decision |
| [`TrajectoryCore.kt`](fuse/core/src/main/kotlin/app/aaps/fuse/core/predictor/TrajectoryCore.kt) | Glucose forecast |
| [`UkfQ1.kt`](fuse/core/src/main/kotlin/app/aaps/fuse/core/signal/UkfQ1.kt) | Causal one-minute filter |
| [`ExpectationAccount.kt`](fuse/core/src/main/kotlin/app/aaps/fuse/core/controller/ExpectationAccount.kt) | Meal expectation account |
| [`SlowCorrectionChannel.kt`](fuse/core/src/main/kotlin/app/aaps/fuse/core/controller/SlowCorrectionChannel.kt) | Positive temp basal channel |
| [`LowThreatGate.kt`](fuse/core/src/main/kotlin/app/aaps/fuse/core/controller/LowThreatGate.kt) | The only path to a protective zero |
| [`FuseTbrTranslator.kt`](fuse/plugin/src/main/kotlin/app/aaps/fuse/plugin/FuseTbrTranslator.kt) | From decision to SMB and temp basal |
| [`FusePumpGate.kt`](fuse/plugin/src/main/kotlin/app/aaps/fuse/plugin/FusePumpGate.kt) | Pump allowlist |
| [`FuseStateJson.kt`](fuse/plugin/src/main/kotlin/app/aaps/fuse/plugin/export/FuseStateJson.kt) | The trail record (rule set 55, schema 5) |

**AAPS stays in charge of the pump.** FUSE produces a normal AAPS result. Constraints, queue, retries, pump
communication and treatments stay with AAPS, and the FUSE modules do not use pump driver code. (The AAPS 4.0 port of
this fork does carry a few small changes in pump code, for example a shorter Medtrum wait after a bolus. The CI guard
from the 3.4 line has not been ported yet.)

## What changed in FUSE 2

FUSE 2 is a **consolidation**: fewer mechanisms, each easier to explain.

- **Removed:** the direct meal dose, the immediate share and the immediate release at the meal button, the meal
  "foundation", the first version of the expectation account, and the meal parts of the liveness channel. 28 old
  settings are kept only so that backups and the way back to FUSE 1 keep their values; they are not read.
- **The meal path is now the expectation account** (see above).
- **Base:** AndroidAPS 4.0, on the author's pump since 18.10.2026.
- **New in October 2026:** the AAPS SMB switch applies to FUSE, and the slow correction channel (positive temp basal,
  switch, off by default), with the same night and rebound deadbands as SMB.
- **New in November 2026:** the joint meal balance for bolus-calculator meals, with eCarbs and basal withdrawal (see
  *Bolus-calculator meals*); a correction deadband for SMBs outside meals and a scaler per time of day for the meal
  button (both off by default).

## Status

> "Tested" below means *covered by automated JVM tests*. It does not mean clinically evaluated or proven in daily life.

| Area | Code | Field experience |
|---|---|---|
| Signal, observer, forecast, controller | implemented, tested | daily use since 15.08.2026 |
| Limits: guard floor, exposure, capIOB, maxIOB, deadbands | implemented, tested | daily use |
| Ledger, publication gate, release of never-sent SMBs | implemented, tested | daily use |
| Meal button and expectation account (FUSE 2) | implemented, tested | in use since mid-October 2026 |
| AndroidAPS 4.0 base | ported | daily use since 18.10.2026 |
| Slow correction channel (positive temp basal) | implemented, tested, off by default | first live use on 21.10.2026 |
| Liveness channel, zero latch, partial basal | implemented, tested, off by default | switched on by the operator at times |
| Meal balance for bolus-calculator meals, eCarbs, basal withdrawal | implemented, tested (JVM, closed-loop simulation) | none yet |
| Correction deadband, scaler per time of day | implemented, tested, off by default | none yet |
| Real pump | Medtrum Nano only | one user |
| General pump support | not available | — |
| Clinical efficacy or safety claim | **none** | — |

About 2,650 automated tests cover `fuse/**` (about 1,360 in `fuse/core` and 1,300 in `fuse/plugin`). That number is not
a quality claim. The user interface counts as checked only after someone has looked at the device.

### What FUSE deliberately does not do

- It does not invent carbs, COB or a meal size.
- It does not dose on pumps that have not been specifically reviewed.
- It does not treat the absence of an observation as evidence.
- It does not claim that delivered insulin can be taken back — the books exist because it cannot.
- It does not raise basal unless the slow correction channel is switched on, and then only within its cap, maxIOB and
  its stop rules.

## Branches and versions

| Branch | What it is |
|---|---|
| `4.0.0.0+fuse2.0.0-toni` | **This branch.** AAPS 4.0 + FUSE 2, the author's production line. |
| `3.4.2.5+fuse2.0.0-toni` | FUSE 2 on AAPS 3.4 — frozen way back. |
| `3.4.2.5+fuse1.0.0-toni` | FUSE 1 on AAPS 3.4 — frozen. Its README and `FUSE_ARCHITECTURE.md` describe FUSE 1 and are partly outdated. |

A branch name is not a version, and `2.0.0` does not mean "release criteria met" — there are no public release
criteria. A build is identified by the `build.head` and `build.committed` fields in the trail, not by a branch name.

## Repository map

| Path | Content |
|---|---|
| [`fuse/core`](fuse/core) | Dosing logic in pure Kotlin |
| [`fuse/plugin`](fuse/plugin) | AAPS adapter, UI, settings, ledger, trail |
| [`core/ui`](core/ui) | Shared meal dialog and button (`compose/fuse`, `strings_fuse.xml`) |
| everything else | AndroidAPS 4.0 |

---

<a id="deutsche-kurzfassung"></a>

## Deutsche Kurzfassung

> [!CAUTION]
> **Persönliche Forschungssoftware — keine unterstützte AAPS-Variante, keine Freigabe, kein Medizinprodukt.** FUSE
> steuert seit dem 15.08.2026 eine echte Insulinpumpe, bei genau **einem** Menschen (dem Autor), auf **einem**
> Pumpenmodell (Medtrum Nano), mit **einem** CGM. Keine unabhängige Prüfung, keine klinische Bewertung. Jede nicht
> ausdrücklich freigegebene Pumpe ist gesperrt.

**Was FUSE ist.** FUSE (*Full-loop Unannounced-disturbance Safety & Exposure Controller*) ersetzt in AAPS den
Dosier-Algorithmus, also das, was sonst OpenAPS SMB oder autoISF rechnet. Pumpe, CGM und die AAPS-Grenzen bleiben bei
AAPS. Dieser Zweig ist FUSE 2 auf AAPS 4.0.

**Die Idee.** FUSE entscheidet jede Minute, **wie viele Einheiten** Insulin nötig sind, prüft diese eine Zahl gegen alle
Grenzen und führt Buch über jede Einheit, bis AAPS sie als IOB zeigt. Es braucht einen CGM-Wert **pro Minute** und
**keine** Kohlenhydrat-Eingaben. Fehlt eine Information, gibt FUSE kein neues Insulin — das Profilbasal läuft weiter.

**Abgabewege.** SMB (schnell), Profilbasal und Schutz-Null (nur bei gemessenem Tief oder bei Fall mit zu viel Bolus an
Bord). Dazu abschaltbar: der **langsame Kanal** — eine positive TBR wie die High-Temp bei autoISF, in Stufen
von 0,25 × Profilbasal bis Faktor × Profilbasal (nachts auf Wunsch ein eigener, kleinerer Faktor mit eigenen Zeiten,
ab Werk 22–6 Uhr), gemeinsam mit dem SMB unter maxIOB, mit Stopp bei Fall, Schutz-Null, Nacht- und Rebound-Totband —,
der Druck-Kanal (im Code: Liveness-Kanal) und die stufenweise Rückkehr aus der Null. Nach einer Mahlzeit aus dem Bolusrechner kommt die
**Basal-Rücknahme** der gemeinsamen Bilanz hinzu (unten): eine niedrigere TBR, nie bis auf die echte Null.

**Mahlzeiten.** Ein Knopf erklärt „jetzt kommt eine Mahlzeit“ — ohne Kohlenhydrate. Für die Mahlzeit-Frist (Vorgabe
120 min) gelten die größeren MEAL-Grenzen. Mit einer **Erwartungskurve** (Wirkung nach 30/60/90/120 min) öffnet der
Knopf ein **Erwartungskonto**: ein einmal gebuchtes Budget, ein erster Teil sofort bei stabilem Zucker, der Rest, wenn
sich die Mahlzeit zeigt. Korrigiert wird nur nach unten; ein Tief sperrt die Erwartung, bis es vorbei ist — danach läuft
das Konto von selbst weiter, ohne Bestätigung. Steigt der Zucker (mindestens +1 mg/dl pro Minute in zwei Werten
hintereinander, über der Einstellung „Mahlzeit steigt ab“), kommen die weiteren Portionen ohne Spätwirkungs-Prüfung; den Guard
prüft jede mit der angekündigten Mahlzeit. Ein gemessenes Tief, das gemessene Abwärtsrisiko, maxIOB und die Portionsgrenzen halten weiter. Zeigt sich die Mahlzeit
größer als die Kurve, darf das Konto den Überschuss zusätzlich geben, höchstens den eingestellten **Nachschlag** (Anteil
des Budgets, ab Werk 0 = aus). Am Knopf wählt man „Mahlzeit“, „Snack“ (dasselbe Konto mit dem kleineren
Snack-Skalierer, ab Werk 1,0 — nie mehr als eine Mahlzeit) oder „Nur Marker · 0 U“; jeder Knopf zeigt, wie viel
höchstens sofort abgeht. Der Dialog ist kompakt (29.11.2026): oben stehen nur die Hinweise, die man sofort sehen muss
(gemessenes Tief, manueller Bolus der letzten Stunde, ablaufendes Evidenz-Fenster), in der Warnfarbe; eine Zeile über
den Knöpfen nennt immer das Budget; die erklärenden Sätze öffnet „Erklärung“. Bei „Nur Marker“ geht beim Druck nichts ab, und der Druck-Kanal bleibt im Fenster an (mit
den Mahlzeit-Grenzen und eigener Schwelle „Druck-Schwelle Nur Marker“, 0 = Tag/Nacht) — gedacht für langsame oder
fettreiche Mahlzeiten. Ein Tief im Fenster hält den Kanal danach nicht zurück (das Rebound-Fenster sperrt keine
Mahlzeit); gemessenes Tief, erwartetes Tief und fallender Zucker stoppen ihn weiter. Ohne Kurve dosiert FUSE wie ohne
Marker.

**Skalierer je Tageszeit (neu im November 2026, ab Werk aus).** Auf Wunsch gilt für „Mahlzeit“ je Tageszeit ein eigener
Skalierer: Frühstück ab 04:00, Mittag und Abend ab zwei einstellbaren Uhrzeiten (ab Werk 10:30 und 15:00); 0 = der
allgemeine Skalierer. Er ersetzt ihn ganz und ändert damit das Budget **und die Anfangsportion**. Es zählt die Uhrzeit
des Drucks; das Konto hält den Skalierer fest. Ein Snack bucht weiter höchstens so viel wie die Mahlzeit dieser
Tageszeit, „Nur Marker“ und Mahlzeiten aus dem Bolusrechner bleiben unberührt. Stehen die Uhrzeiten nicht in der
Reihenfolge 04:00, Mittag, Abend, ist die frühe Versorgung aus, und die Einstellungen nennen den Grund.

**KH und Absorptionszeit am Knopf (neu im November 2026).** Der Dialog hat für „Mahlzeit“ zwei freiwillige Zahlen mit
den Bedienelementen des KH-Dialogs: die Netto-KH der Mahlzeit in Gramm (Zahlenfeld mit −/+ und denselben
Schnellknöpfen) und ihre Absorptionszeit in halben Stunden — gedacht für Werte aus einer Foto-App. 0 lässt alles, wie
es war; jede Angabe wirkt für sich. Die **KH bestimmen Höhe und Menge**: das
Kurvenende wird KH / IC (Skalierer = KH-Insulin durch Kurvenende, höchstens 2 — dieselbe Rechnung wie beim Bolusrechner)
und ersetzt für diese Mahlzeit den eingestellten Skalierer. Das **Budget ist die Mahlzeitmenge selbst** (KH / IC,
höchstens das Budget-Maximum): auf die Ankündigung hin gibt das Konto nie mehr, als die Mahlzeit braucht, und schon
gedeckte KH geben später nicht erneut Insulin frei. Mehr kommt nur aus der Messung (gemessener Anteil, Normalbedarf,
Nachschlag) — KH / IC ist also keine Grenze für spätere Korrekturen. Die **Absorptionszeit bestimmt den Verlauf**: sie
zählt vom Essen bis zum Ende der Aufnahme, und der Verlauf erreicht die ganze angesagte Mahlzeit genau dann. Die Kurve
dieser Mahlzeit behält Form und Beginn, nur ihre Zeitachse wird so gestreckt oder gestaucht, dass ihr Ende (eingestellt
120 Minuten) auf der Absorptionszeit liegt (die Zeit zählt zwischen 1 und 5 Stunden); eine Wartezeit am Anfang gibt es
nicht. Eine langsame Mahlzeit wird damit über längere Zeit erwartet, auch über Minute 120 hinaus. Ihr
Mahlzeitfenster ist die Absorptionszeit (mindestens 120, höchstens 300 Minuten) statt der Einstellung. Die
**Anfangsportion wird gerechnet, nicht gedeckelt**: eingestellter Anteil am frühen Bedarf dieses Verlaufs, höchstens die
Mahlzeitmenge; bei einer Mahlzeit mit Eingabe prüfen Guard und Spätwirkung sie zusammen mit dem angekündigten Verlauf,
so zählen vorhandenes Insulin, die neue Menge und die Mahlzeit je einmal (ohne Eingabe wird sie wie bisher gehoben).
Weitere Portionen rechnen die Mahlzeit nur an, soweit die Messung sie bestätigt. Nur mit Absorptionszeit, ohne KH,
bleibt die Höhe die eingestellte, und das Budget ist der kleinere frühe Bedarf der beiden Verläufe. **Was es nicht
ist:** ein Modell für den zeitlichen Verlauf der KH-Wirkung, kein Modell für zusätzlichen Insulinbedarf durch Fett und
Eiweiß — der wird weiter aus dem gemessenen Verlauf ermittelt. Ohne Eingabe läuft die Kurve wie eingestellt und
erreicht die ganze Mahlzeit bei Minute 120. Der Knopf zeigt die Menge für diese Mahlzeit vor dem Druck; eine Zahl, die
noch getippt wird, übernimmt der Druck zuerst — ändert sich dadurch die Eingabe, zählt erst der nächste Druck. Seit dem
26.11.2026 schreibt „Mahlzeit“ mit KH einen **normalen KH-Eintrag** zur Zeit des Drucks, ohne Dauer, die Absorptionszeit
in der Notiz: er steht in der Behandlungsliste, im COB der Startseite und in Nightscout. FUSE zählt ihn nicht doppelt
(FUSE dosiert ohne COB und liest KH-Einträge nur als eCarbs einer Rechner-Mahlzeit, die immer eine Dauer haben). Der
AAPS-Bolusrechner rechnet ihn mit gesetztem COB-Häkchen als COB mit, wie jeden KH-Eintrag; den COB-Abbau von AAPS ändert
die Notiz nicht. Wird die Mahlzeit binnen 15 Minuten nach dem Druck zurückgenommen, war es ein Versehen und der Eintrag
fällt mit; später ist gegessen, und er bleibt. „Snack“, „Nur Marker“ und
Mahlzeiten aus dem Bolusrechner nehmen keine Eingabe.

**Die beiden Zahlen aus einem Foto (neu am 29.11.2026, ab Werk aus).** Mit dem Schalter „Mahlzeit aus Foto“ hat der
Dialog den Knopf „Foto“. Er öffnet die Foto-Schätzung der Viewer-App: der Viewer macht die Fotos, fragt sein Modell und
gleicht mit seiner Bibliothek ab (Produkte mit Etikettwerten, gewogene Referenzmahlzeiten, Geschirr als Maßstab) — die
Menge kommt immer vom Foto. Zurück kommen KH-Menge, Absorptionszeit, ein kurzer Name und die Kennung des Scans, kein
Foto. FUSE prüft die Werte und stellt sie in die beiden Felder; sie lassen sich ändern, und erst der Druck auf
„Mahlzeit“ kündigt die Mahlzeit an — die Übergabe selbst dosiert nichts. Ein Ergebnis gilt 15 Minuten und für einen
Druck. Die Kennung des Scans steht am Marker und im Trail (`markerScanId`), damit der Viewer die Mahlzeit später mit
ihrem Scan vergleichen kann.

**Auch umgekehrt: vom Viewer in den Dialog (neu am 30.11.2026).** Eine im Viewer selbst geschätzte Mahlzeit hat dort
einen Knopf, der AAPS mit dem Mahlzeit-Dialog öffnet, die beiden Felder ausgefüllt. Der Viewer startet dafür einen
kleinen Einstieg von FUSE „mit Ergebnis“ — nur dann nennt Android die aufrufende App —, und FUSE nimmt Werte nur vom
Paket des Viewers an, wie beim Knopf „Foto“. Es gelten derselbe Schalter „Mahlzeit aus Foto“, dieselben Prüfungen und
dieselben 15 Minuten; auch hier kündigt erst der Druck auf „Mahlzeit“ die Mahlzeit an. Kann der Dialog nicht öffnen
(eine Mahlzeit läuft, der Schalter ist aus), sagt eine Zeile auf dem Hauptbildschirm, warum.

**Mahlzeiten aus dem Bolusrechner (neu im November 2026).** Mit dem Schalter „Bolusrechner-Mahlzeiten anrechnen (HCL)“
(ab Werk aus) ist ein Rechner-Bolus mit KH eine angekündigte Mahlzeit. Sie bekommt jetzt zusätzlich eine **gemeinsame
Bilanz G** = (BG − Ziel + max(angekündigter Rest × ISF, r × τ)) / ISF − (IOB + Transport), ohne eigenen Schalter.
- Angekündigt sind der Rest der Rechner-KH nach der Erwartungskurve und der Rest der eCarbs. FUSE liest dafür nur die
  eCarbs des Rechners (Knöpfe Kuchen und Pizza) und zählt jeden Teil wie COB ab seinem Zeitpunkt.
- Die gemessene Fortsetzung hält G bei größeren Mahlzeiten offen; die gemeldete Menge ist keine feste Obergrenze.
- SMB und langsamer Kanal bekommen zusammen höchstens G.
- Ist G negativ und der Anstieg vorbei, nimmt FUSE Basal zurück, je Befehl höchstens die Überdeckung.
- Eine neue Rechner-Mahlzeit übernimmt laufende eCarbs der vorigen mit Herkunft und verbuchter Aufnahme.
- Ohne Rechner-Mahlzeit rechnet FUSE wie bisher.

Grenzen: Bei sehr schneller Aufnahme kann ein späteres Tief bleiben; G kostet etwas Zeit über dem Bereich; die
Rücknahme wirkt erst nach dem Anstieg.

**Sicherheit.** Alle Prüfungen lesen die pessimistische Bahn. Grenzen unter anderem: Guard-Boden 70 mg/dl,
Expositionsgrenze je Profil (Korrektur 3,0 U, Mahlzeit 7,0 U), capIOB = max(Netto-IOB, Bolus-IOB), maxIOB, Nacht- und
Rebound-Totband, AAPS-SMB-Schalter, Pumpen-Freigabeliste und ein Ledger mit Veröffentlichungstor. Neu im November 2026:
ein **Korrektur-Totband** (ab Werk 0 = aus) — außerhalb einer erklärten Mahlzeit gibt der Normalweg unter Ziel plus
diesem Wert keinen SMB, zu jeder Tageszeit; die Kanäle bleiben unberührt.

**Anzeige.** Im Hauptgraphen trägt jeder BG-Punkt die Farbe dessen, was FUSE in diesem Zyklus durfte oder tat (ein Tief
bleibt rot); der langsame Kanal steht als Band mit Faktor, Menge und Ende, die SMB-Dreiecke zeigen ihre Quelle
(Mahlzeitkonto, Normalweg, andere) samt Summe je Serie. Gedrückt halten zeigt Zustand, Bindung und Bedarf; eine kleine
Legende erklärt die Farben. Ihre erste Zeile ist ein Schalter: Punkte in der Farbe des FUSE-Zustands oder schlicht in der
Farbe ihres Bereichs (grün, gelb darüber, rot darunter); Bänder, Dreiecke und Summen bleiben in beiden Sichten. Reine
Anzeige, abschaltbar. Unter der Zeile mit dem BG-Wert steht der **FUSE-Chip**:
zugeklappt der Zustand des letzten Zyklus und bis zu vier angeheftete Werte, aufgeklappt neun Kacheln entlang der
Dosierkette (Störung r, Bedarf, Anteil, SMB, Grenze, Kanal) sowie Guard, Spätwirkung und Mahlzeit. Am unteren Anschlag
steht bei Guard und Spätwirkung „zu“ statt einer Zahl; zugeklappt zeigt das Konto seine Menge, solange es liefert, sonst
seinen Zustand (pausiert, wartet, gesperrt ...). Eine Kachel antippen heftet sie an, lang drücken öffnet den
FUSE-Reiter; ein Zyklus älter als zehn Minuten wird grau und nennt sein Alter.
Der Chip ersetzt den Bedarf-Chip neben IOB und COB. Rechnet der Regler in einem Zyklus keinen Bedarf, weil der Normalweg
am Guard stoppt und die Portion aus dem Mahlzeitkonto kommt, zeigen Chip und Halte-Pille den Bedarf des Kontos, mit dem
Zusatz „aus dem Konto“.

**Warnungen und Fork-Diagnose.** Keine davon gibt Insulin oder hält welches zurück. *Insulin wirkt nicht*: der Zucker
steigt rund eine Stunde, obwohl deutlich Insulin wirken müsste (Alarm mit Ton). *FUSE rechnet nicht*: die Zyklen enden
ohne Eingang, während der Zucker hoch ist oder steigt — erst sichtbar ohne Ton, später laut. Texte, die mit
*Fork-Diagnose* beginnen, sind die eigene Auswertung des Forks und keine Meldung der Pumpe: der Medtrum-Patch sendet
die gemessene Stellung seines Kolbens, der Treiber nutzt sie nicht. Steht der Kolben trotz gemeldeter Abgabe, kommt ein
Alarm mit Ton. Läuft er deutlich zu kurz, kommt ein Hinweis ohne Ton (wahrscheinlich wurde weniger Insulin abgegeben,
als die Pumpe zählt), und steigt dabei der Zucker trotz Insulin, eine Warnung ohne Ton. Die Medtrum-Seite zeigt dazu
den Block *Fork-Diagnose*: Kolbenweg in Schritten je IE und als Anteil am Üblichen, rohe Alarmbits, einen unbekannten
Statuscode und den letzten Alarm-Eintrag der Pumpe. Ein laufender Kolben beweist nur, dass Insulin das Reservoir
verlassen hat — nicht, dass es wirkt.

**Einstellungen (neu im November 2026).** Die Einstellungen sind nach der Frage geordnet, nicht nach den Bauteilen des
Reglers, und sie sind Seiten statt einer langen Liste. Die Startseite zeigt fünf Hauptbereiche — Mahlzeiten,
Korrekturen, Schutz und Insulingrenzen, Signal und Prognose, Anzeige und Diagnose — und ein Suchfeld. Ein Hauptbereich
öffnet eine Seite mit seinen Bereichen, ein Bereich eine Seite mit seinen Werten; jede Seite trägt ihren Titel und den
Weg zu ihr fest im Kopf, und Zurück führt auf die vorige Seite an ihrer Stelle. Ein Wert ist eine Zeile: Name links,
Wert rechts, darunter höchstens die berechnete Zeile. Jeder Wert hat genau einen Ort; wo eine zweite Stelle naheliegt,
steht ein Verweis. „Erweitert“ gehört zum jeweiligen Thema und steht abgesetzt am Ende der Seite seines Hauptbereichs.
Die erste Zeile jeder Erklärung sagt, wofür der Wert gilt; ein umbenannter Wert nennt am Ende seinen alten Titel
(„Bisher: …“), damit die Suche ihn findet. Im Menü und auf der Startseite heißt der Liveness-Kanal „Druck-Kanal“, der
Schwanz-Guard „Spätwirkungs-Prüfung“ bzw. „Spätwirkung“ (im FUSE-Reiter weiter „Schwanz“), der langsame Korrekturkanal
„Langsamer Kanal“, das
Erwartungskonto mit der frühen Versorgung „Mahlzeit-Versorgung“ und die Mahlzeiten-Frist „Mahlzeitfenster“. Schlüssel,
Werte, Vorgaben und Dosierverhalten sind unverändert. Der Einstellungsbericht im FUSE-Reiter folgt derselben Gliederung.

**Architektur.** `fuse/core` enthält die Dosierlogik in reinem Kotlin ohne Android. `fuse/plugin` verbindet sie mit AAPS:
Zyklus, Übersetzung in SMB und TBR, Ledger, Trail und Oberfläche. AAPS bleibt Herr über die Pumpe. Jeder Zyklus steht
als JSON-Zeile in `Documents/aapsLogs/fuse_state_history.jsonl`; FUSE enthält keinen Netzwerkcode.

**Ehrlicher Stand.** Rund 2.650 automatische Tests auf der JVM — kein klinischer Nachweis. Der langsame Kanal
war am 21.10.2026 zum ersten Mal im Einsatz.

---

## Upstream and provenance

This fork is based on [AndroidAPS](https://github.com/nightscout/AndroidAPS). The upstream documentation still applies to
the rest of the app: [AAPS documentation](https://wiki.aaps.app). Related autoISF work:
[ga-zelle/autoISF](https://github.com/ga-zelle/autoISF) and [T-o-b-i-a-s/AndroidAPS](https://github.com/T-o-b-i-a-s/AndroidAPS).

FUSE behaviour is defined by the source code and the tests in this repository. Research notes and personal health data are
intentionally not part of the repository.
