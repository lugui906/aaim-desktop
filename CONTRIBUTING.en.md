# Contributing (English | [中文](CONTRIBUTING.md))

Thanks for contributing to Aaim! Copyright (C) 2026 TS Soft · BSSN AI Programming Club. Licensed under GPL-3.0.

## Code of conduct
- Be respectful; focus on reproducible facts and minimal diffs.
- Never commit API keys, credentials, or private conversation history.

## Development setup
- Desktop: JDK 17+, Gradle, Python 3.11+ (Office extras).
- Android: Android SDK, JDK 17+, optional `adb` for device testing.

## Branching & releases
- `main` is releasable; every release gets an annotated tag `v<version>` (`android-v<version>` on Android) for easy rollback.
- Commit style: `release: Aaim <version> — <summary>` or `fix/feat/docs: <summary>`.
- Do not rewrite already-pushed tags.

## Workflow
1. Open an Issue using `.github/ISSUE_TEMPLATE` before large changes.
2. Keep module boundaries intact (see [`docs/ARCHITECTURE.en.md`](docs/ARCHITECTURE.en.md)).
3. Run tests:
   - Desktop: `./gradlew selfTest --offline` (or `./gradlew check`), plus `node --check src/main/resources/web/app.js`.
   - Android: `./gradlew test`.
4. Add a `CHANGELOG.md` entry; update `VERSION` when bumping the release.
5. Commit & push (local auto-sync runs every 2 minutes with a 20s debounce).

## Design invariants
- All cost optimizations happen on the **send side**, never by hiding default tools.
- Do not edit the system prompt; tune tool descriptions/manuals instead.
- `read` / `readFile` content must be sent complete to the model; history thinning must keep the prefix cache stable (`HistoryThinner`).

## License
By contributing you agree to license your work under GPL-3.0.
