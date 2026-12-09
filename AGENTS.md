# foyer

A room management library for Kotlin servers. One room is one coroutine (an actor) that owns its
state and handles its input serially, so users write no locks.

- `foyer-core` — rooms, matchmaking, timers and delivery
- `foyer-ktor` — connects `foyer-core` to Ktor's WebSocket routing

## Commands

```bash
./gradlew build          # compile, test and ktlint
./gradlew test           # tests only
./gradlew ktlintFormat   # fix formatting
```

Run `./gradlew build` after every code change. Runtimes are pinned in `mise.toml`.

## Language

- Everything in the repository is in English: code, comments, KDoc, error messages, test names,
  documentation, commit messages and pull requests.
- Talk to the maintainer in Japanese, including in code reviews.

## Design constraints

- `foyer-core` depends on kotlinx-coroutines only. Never add Ktor or serialization to it.
- `foyer-ktor` does not choose a serialization format. The application's `contentConverter` does.
- Only `Room` and `Matchmaker` actors own mutable state. Send them input through their `Channel`
  instead of adding locks.
- A caller must never be left waiting. When an actor stops, settle every command still queued.
- The library reads `Member.id` and nothing else about a member. Keep application concepts such as
  nicknames, scores and teams out of the API.

## Code style

- Explicit API mode is on. Keep declarations `internal` or `private` unless users need them.
- Compile with JDK 25, target JVM 17. Do not use JDK APIs newer than 17.
- Source files go directly in `src/*/kotlin`, without package directories.
- No wildcard imports.
- Gradle project names must match the artifact IDs, or `includeBuild` stops substituting them.

### Comments

Write almost none. Keep a comment only when the code cannot say it: a constraint that breaks
silently, or surprising language or library behavior. One line, stating the constraint.

Do not restate the code or the test name, and do not record the history of a change.
Public API gets short KDoc covering what a caller needs to know.

## Tests

- Add or update tests with every behavior change, using `kotlin.test`.
- Name tests as sentences in backticks.
- Use virtual time: `runTest`, with `{ testScheduler.currentTime }` as the time source. Never sleep.
- Build data inside each test. Do not keep mutable fields on test classes.
- Assert literal expected values rather than recomputing them.
- Test foyer's behavior, not that of Ktor or kotlinx-coroutines.

## Documentation

`README.md` covers installation and usage only. Update it when the public API changes.
