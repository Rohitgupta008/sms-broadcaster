# GST Reminder – SMS broadcaster

A lightweight Android app that takes the monthly GST non-filer Excel sheet and sends each dealer
who has not filed a short, personalised reminder SMS from your own SIM. It stays within a daily
SMS limit (default 100) and carries the rest over to the next day automatically.

## Features
- **Import `.xlsx` / `.csv`**: finds the header row by itself (title rows above it are fine),
  picks the sheet that has mobile numbers, and reads `GSTIN`, `Trade Name`, `STATUS`, `MOBILE NO.`
  (also supports separate `GSTR-1` / `GSTR-3B` columns).
- **Return period** is read from the title (e.g. `Return Period: 05/2026`) and can be edited before importing.
- **Short, personalised SMS**, kept to one SMS (≤160 characters). Long names are shortened automatically
  ("M/S X Private Limited" → "X Pvt Ltd").
- **Daily limit and carry-over**: sends up to the limit, and the rest go out at the next daily run (default 10:00 AM).
- **Tracking**: each SMS shows Queued → Sent → Delivered, or Failed with the reason. Failures are retried
  up to 3 times, and sending stops after 3 failures in a row (no signal, no balance, or operator limit).
- **Dashboard**: dealers / filed / not filed, SMS delivered / sent / queued / failed / no mobile,
  today's usage and an estimated finish date. Filter chips and search help you find dealers.
- **Monthly**: importing a new month starts a new list. Re-importing an updated sheet for the
  **same** month updates dealers by GSTIN, and anyone who has filed since is removed from the queue.
- **Updated list mid-month**: re-importing the same period offers *Update statuses only* or a
  *New reminder round* (remind everyone still not filed again). Either way, dealers still waiting from
  before go to the **top of the queue** and those who filed are removed.
- **Remind again without a new sheet**: *Remind all not filed again* (home screen or ⋮ menu) queues
  another reminder for everyone in the current list who hasn't filed; dealers still waiting go first.
- **Replace or clear a list**: importing a sheet with mostly different dealers for the same month
  suggests *Replace the current list*; ⋮ → *Clear current list* removes it at any time.
- **Reliable background sending** (personal edition): sending runs with a "Sending…" notification so
  the phone doesn't stop it; you get a notification when it stops, finishes or hits the daily limit,
  and a watchdog restarts it if the phone kills it. Settings → *Background sending* → Allow.
- **Dual SIM**: optionally use both SIM cards, each with its own daily limit (Settings → SIM cards).
  The app sends from the SIM with more SMS left; in one-tap mode it tells you which SIM to pick.
- **Dealer page**: shows the message and history, with buttons to send or resend, call, mark as filed or edit the mobile number.
- **Export** a CSV status report.

## Two editions, one codebase
| | Personal (GitHub) | Play Store |
|---|---|---|
| One-tap sending (Messages opens with the text ready, you tap Send) | ✅ | ✅ |
| Automatic sending from the SIM + daily auto-run | ✅ (choose in Settings → Sending mode) | ❌ switched off, no SMS permission |
| In-app updates | ✅ from GitHub releases | via Play Store |
| Output | `GST-Reminder.apk` (release) | `GST-Reminder-play.aab` (build artifact) |

Everything lives on `main`. The Gradle flavors `personal` and `play` decide which permissions are in the
manifest (`app/src/personal/AndroidManifest.xml`) and set the `AUTO_SMS` / `SELF_UPDATE` flags.

## Install
1. On the phone, open **https://github.com/Rohitgupta008/sms-broadcaster/releases/latest/download/GST-Reminder.apk**
   (sign in to GitHub in the browser first if the repo is private).
2. Open the downloaded file and allow "Install unknown apps" for your browser once.
3. Later builds are signed with the same key, so they install as updates and keep your data.

> The app is installed directly (not from Play Store), because Google Play only allows SMS-sending
> permission for default SMS apps.

## Monthly use
1. Tap **+** and choose the month's Excel file. Check the preview (sheet, columns, period, sample SMS) and tap **Import**.
2. Tap **Send now**, or let the automatic daily run send it.
3. The first time, Android asks for SMS permission. It may also ask about *"sending a large number of
   SMS messages"*: tick **Remember my choice** and tap **Allow**.
4. Check the list for Delivered / Failed. Use **Export report** to share the status.

## Excel format
One sheet, header row with at least:

| GSTIN | Trade Name | STATUS | MOBILE NO. |
|---|---|---|---|
| 23AAAAA0000A1Z5 | ABC Traders | FILED / blank | 98xxxxxxxx |

`STATUS` = `FILED` (or Yes / Y / ✓) means filed. Blank or anything else means not filed.
Other columns (Office, Jurisdiction, Turnover…) are kept and shown on the dealer page.

## Project layout
- `core/`: pure Kotlin. Contains the xlsx/csv reader, column detection, status, phone and period parsing,
  SMS length rules and the message builder. Unit tested (`./gradlew -PcoreOnly :core:test`, no Android SDK needed).
- `app/`: the Android app (Kotlin, Jetpack Compose, Room, WorkManager).
- `PLAN.md`: design notes.
