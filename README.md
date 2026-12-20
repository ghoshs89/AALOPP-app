# Puzzle Quest (Android)

Native Android companion app for [AALOPP (Puzzle Quest)](https://github.com/ghoshs89/aalopp), built with Kotlin and Jetpack Compose. It shares the same curriculum bank, adaptive spaced-review engine, eucalyptus-slate dusk UI, and two-way cloud sync with [aalopp.vercel.app](https://aalopp.vercel.app/).

Latest release: **[v1.3.3](https://github.com/ghoshs89/AALOPP-app/releases/tag/v1.3.3)** (`PuzzleQuest-v1.3.3.apk`).

## Core Features

- **Adaptive Event-Sourced Engine**: Replays attempt history deterministically (`SkillStateEngine`, `SessionSelector`) with mastery criteria (4 of last 5 right across 2+ days), spaced review intervals (1, 3, 7, 14, 30 days), per-strand starting bands and slump step-down, Humanities cap (2 per ordinary session), gentle steering toward untouched non-Humanities `new` skills and `MEASUREMENT_DATA`, a 10-minute recent-question cooldown penalty, and soft-gated everyday convention skills.
- **Complete Question & Asset Bank**: Ships all **68 skills and 974 reviewed questions** from `content/questions/*.json`, `content/skills.json`, and `content/themes.json`, plus vector assets from `public/flags`, `public/logos`, and `public/maps`. Includes English reading comprehension and opinion-evidence, Spanish, French, Bengali (`LANG-BN-WORDS`, `LANG-BN-PHRASES`), Race-Track Measurement & Data, Logic & CS, and World & Cars.
- **Home Discovery & Daily Challenge**: Direct-to-learner home screen with category filter chips (`All`, `Math`, `Logic`, `Language`, `World & Cars`), a **Daily Challenge** card with bonus points and streaks, the featured **Race Track Focus Quest** pack (`focus:ixl`), and a compact sync status pill.
- **Interactive Puzzle Player**: Multiple-choice (text and picture choices), numeric keypad, Find-the-Bug with gentle first-mistake nudges, interactive ordering boards, first-time teach cards, hints, scratchpad canvas (with stylus palm rejection), optional voice answers, and Android Text-to-Speech (English, Spanish, French, Bengali `bn-IN` with transliteration stripping). Foreign listening clips default to `0.85x`, include a **Slow (`0.65x`)** replay button next to **Hear it**, and show a missing-voice notice when the tablet lacks that language's voice pack.
- **Two-Way Cloud Sync**: Offline-first SQLite persistence (`PuzzleQuestDatabase`, schema v4) with encrypted Supabase Auth tokens (`AndroidKeyStore` AES-256-GCM). Sign in once under **Grown-ups -> Cloud sync -> Sign in with Google** (Chrome Custom Tab PKCE) to auto-merge local history and sync sessions, attempts, daily challenges, and notes two-way with `aalopp.vercel.app` (event-driven writes + WorkManager every 6 hours + manual **Sync now**).
- **Grown-Ups Dashboard & Progress Report**: PIN-gated parent area (default PIN `1234`, changeable in-app) with Overview charts, Skills progress, interactive Prerequisite Skill Map, Recent Answers log, Parent Notes, player management, in-app update checker, JSON practice-history import, and a shareable Progress Report.

## Tech Stack

- Kotlin, Jetpack Compose, Material Design 3, Navigation Compose
- Local SQLite persistence (`PuzzleQuestDatabase`, v4) + AndroidX WorkManager
- Encrypted OAuth token storage (`AndroidKeyStore` AES-256-GCM)
- Kotlinx Serialization JSON, Coil SVG + AndroidSVG, Android TextToSpeech & SpeechRecognizer
- Bundled Google Fonts (`Baloo 2`, `Nunito`)
- Targets Android API 26 to 36 (Android 8+)

## Install and update

Install the signed APK from [GitHub Releases](https://github.com/ghoshs89/AALOPP-app/releases/latest). On Android 8 or later, open **Grown-ups** and tap **Check for updates**. When a newer stable release is available, choose **Install update**. Android may ask you to allow installations from Puzzle Quest. Return to the app and confirm the installation in Android's installer. Installing over the existing app keeps its local profiles, answers, and notes.

Practice works fully offline. The update check contacts GitHub for release metadata and sends no learner records. The app verifies the APK SHA-256 digest, package name, version code, and signing certificate before opening the installer.

## Sync or import web practice history

- **Automatic two-way sync (recommended):** Open **Grown-ups -> Cloud sync -> Sign in with Google**. On first sign-in, Puzzle Quest merges local and server profiles and keeps syncing automatically across Android and [aalopp.vercel.app](https://aalopp.vercel.app/).
- **Manual JSON import (optional offline transfer):** On [aalopp.vercel.app/parent](https://aalopp.vercel.app/parent), unlock **Grown-ups** and choose **Export practice history**. On Android, open **Grown-ups**, select the learner, choose **Import practice history**, select the downloaded JSON file, and confirm the destination profile. Existing Android answers are kept and previously imported web answers are skipped.

## Publish a release

1. Set `version.txt` to a higher `MAJOR.MINOR.PATCH` version (minor and patch each 0-99). Commit it and tag that commit with the matching `v` prefix.
2. GitHub Actions builds with JDK 21, Gradle 9.3.1, SDK 36, and Build Tools 36.0.0, runs unit tests (`:app:testDebugUnitTest`), signs with `PUZZLE_KEYSTORE_BASE64` and `PUZZLE_KEY_PASSWORD` (alias `puzzlequest`), verifies the APK fingerprint and version, and publishes `PuzzleQuest-vX.Y.Z.apk` to GitHub Releases automatically when the tag is pushed.
3. For local signing, export `PUZZLE_KEYSTORE` as the absolute keystore path and `PUZZLE_KEY_PASSWORD` from private storage, run `gradle :app:assembleRelease`, then run `scripts/verify-release.sh app/build/outputs/apk/release/app-release.apk vX.Y.Z`.
4. Workflows without signing secrets produce an unsigned artifact for offline signing. Only APKs that pass the pinned certificate and version checks are eligible for publication. Never regenerate the publisher key for an update.

For an offline-signed APK, the **Release APK** workflow can also publish from the repository's Git blob store:

```sh
tag="v$(cat version.txt)"
apk=app/build/outputs/apk/release/app-release.apk
scripts/verify-release.sh "$apk" "$tag"
blob=$(base64 < "$apk" | jq -Rs '{encoding:"base64", content:.}' |
  gh api "repos/ghoshs89/AALOPP-app/git/blobs" --input - --jq .sha)
gh workflow run release-apk.yml --ref main -f signed_blob="$blob" -f release_tag="$tag"
```

## Contributors

- **Soumalya Ghosh** (`@ghoshs89`): Project owner, product direction, pedagogy, and real-device testing.
- **Google Gemini (Antigravity)**: Crash fixes (`v1.2.3`), Google OAuth PKCE & two-way cloud sync (`v1.3.0`-`v1.3.2`), CI release signing setup, Bengali language support, expanded IXL/small pools, Race Track Focus Quest, slow replay UX (`v1.3.3`), and documentation.
- **OpenAI ChatGPT**: Initial Android app architecture, Compose UI, SQLite layer, in-app updater, and release pipeline.
