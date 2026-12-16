# Contributing to Todosian

Todosian is an Android todo app that reads and writes Markdown files in a folder you pick on your device. There is no database, no account, and no network access. Every contribution has to keep those properties.

## Before you start

- Search [existing issues](https://github.com/todosian/todosian-app/issues) before opening a new one.
- Open an issue for anything larger than a bug fix or a small polish change. Sorting out the approach first saves a rewrite.
- Bug reports go through the issue templates and should include the app version, your Android version, and how the folder is stored (internal storage, SD card, Syncthing, cloud provider via SAF).

## Development setup

You need JDK 21 and Android Studio with the Android SDK installed. `minSdk` is 30 and `targetSdk` is 37.

```bash
git clone https://github.com/todosian/todosian-app.git
cd todosian-app
./gradlew :app:assembleDebug
```

The debug APK lands in `app/build/outputs/apk/debug/`.

## Checks that must pass

CI runs these on every pull request, so run them locally before you push:

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
./gradlew :app:lint
./gradlew :app:assembleRelease
```

A pull request that fails any of them will not be **reviewed**.

## Branches and commits

Create a branch from an up-to-date `main`. Do not push directly to `main`.

Branch names follow the type prefix:

```
feat/daily-focus-screen
fix/subtask-indent
ref/remove-unused-code
docs/contributing
chore/update-deps
```

Commit messages use `type(scope): short description`:

```
fix(parser): match indentation for subtasks and notes
chore: bump to v2.4
```

## Code rules

These are the ones that get a pull request rejected.

**Files are the source of truth.** Todosian reads and writes Markdown directly. Do not add a database as the primary store, and do not cache file contents between screens. Re-read the file when you show it, because another app may have changed it.

**Preserve everything you did not change.** When a todo is edited, only that line is rewritten. Headings, comments, blank lines, indentation, and unknown metadata stay byte for byte. Tests in `app/src/test/java/com/isotjs/todosian/` cover this, and new parsing or writing code needs new tests next to them.

**No network.** The manifest only declares `POST_NOTIFICATIONS` and `RECEIVE_BOOT_COMPLETED`. Do not add dependencies that need the internet, analytics, crash reporting, or closed-source binaries. That rules out a lot of popular libraries, so check before you build on one.

**All user-facing text lives in `app/src/main/res/values/strings.xml`.** Read it in Compose with `stringResource()`, `colorResource()`, and `painterResource()`. Do not call `LocalContext.current.getString()`, because the read does not survive a configuration change and lint flags it.

**Keep file I/O off the main thread.** Use coroutines. The SAF layer loads a whole document with `readLines()`, so be careful with very large vaults and do not make that worse.

**Match the surrounding code.** Kotlin style, Material 3 components, and the existing naming in the module. Comments are for non-obvious logic only.

## Translations

`fastlane/metadata/android/` currently ships English only. If you add a translation, only do it for a language you actually speak.

## Version numbers

Do not change `versionCode` or `versionName`. Maintainers bump them during release, and a pull request that touches them will be closed.

## Pull requests

- Keep the pull request focused. One feature or one fix, with tests where the change is testable.
- Describe what changed and how you tested it, including the device or emulator you ran it on.
- If your change touches Markdown parsing or writing, say which files you verified stay unchanged.
- AI-assisted work is welcome, but you are responsible for understanding and testing what you submit.

## License

Todosian is licensed under Apache 2.0. By contributing you agree that your work is released under the same license.
