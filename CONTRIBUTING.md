# Contributing to ScanGlint

ScanGlint is a local-first Android document scanner. Anyone can submit a pull
request from a fork. A small bug fix, a clearer translation, a regression test
or a documentation correction can go straight to a PR; you don't need an
invitation. For a new feature, dependency, permission or change to a public
workflow, [open an issue](https://github.com/Majkey25/ScanIt/issues/new/choose)
first so the maintainer can discuss the scope before you spend time on it.

## Run the contributor build

Fork this repository on GitHub, clone your fork, and make a branch from current
`main`. Use JDK 17 and Android SDK Platform 37.1. In Android Studio, open the
checkout and select the `internalDebug` variant. Or, from the repository root:

```sh
./gradlew :app:testInternalDebugUnitTest :app:lintInternalDebug :app:assembleInternalDebug
```

On Windows PowerShell, replace `./gradlew` with `.\gradlew.bat`. The output is
`app/build/outputs/apk/internal/debug/app-internal-debug.apk`. This is a separate
internal app, not an update to anyone's Play or GitHub install. No production
keystore, Play account, API key or paid service is needed. The first dependency
download needs network access. The full [Android CI](.github/workflows/android-ci.yml)
also builds the distribution variants and verifies their unsigned artifacts.

## Useful first changes

- **Translation:** Compare a Czech result or error message in
  [the strings file](app/src/main/res/values-cs/strings.xml) with what the app
  actually does. Correct one misleading message and show the before/after text
  in context; keep format placeholders intact.
- **Accessibility:** Open the result screen with a synthetic scan, turn on
  TalkBack and navigate its actions. If a button has an ambiguous announcement,
  report the actual and expected labels, then test the fix on that screen.
- **Saving:** Reproduce a PDF-save or replacement edge case with a generated
  document. Show whether the original file and the user's choice survive; add
  a regression case to the relevant [unit tests](app/src/test/java/com/majkeylab/scanit).

These are starting points, not claims that a bug already exists. Search open
issues and PRs before starting; avoid speculative fixes or duplicate work.

## Send one reviewable change

1. Explain the user-visible problem and what your change does. Keep unrelated
   refactors, generated outputs and dependency updates out of the PR.
2. Run the relevant checks. For behavior changes, show how to exercise the
   changed path, the expected result and what you observed. Identify checks not
   run; distinguish a unit test, an emulator and a real phone. For docs-only
   changes, verify the instructions or links you touched.
3. Open a PR from your branch to `Majkey25/ScanIt:main`. The maintainer reviews
   the change and its CI results before deciding whether to merge. A first-time
   fork workflow may need maintainer approval. Passing CI alone isn't approval.
   AI-assisted work is welcome on the same terms: understand it, verify it, and
   be ready to respond to review. Don't submit repeated or untested changes.

Use synthetic documents and redact file paths, content URIs, device identifiers
and credentials from screenshots or logs. Never upload signing keys or ask for
release access. Report vulnerabilities through [the private security
channel](SECURITY.md), not a public issue or PR.

Only contribute material you have the right to submit under this project's
[current MIT license](LICENSE). Keep third-party notices and attributions
intact. Older releases retain the terms shipped with them.
