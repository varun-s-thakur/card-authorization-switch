---
paths:
  - "**/*.gradle.kts"
  - "gradle/**"
---

Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Gradle rules (9.x, Kotlin DSL)

- **Wrapper only.** Use `.\gradlew.bat`. No global Gradle install. The wrapper files, including
  `gradle-wrapper.jar`, are committed.
- **Keep the wrapper checksum.** `gradle/wrapper/gradle-wrapper.properties` carries
  `distributionSha256Sum`; Gradle fails the build if it does not match. Upgrade with
  `.\gradlew.bat wrapper --gradle-version <x.y.z>` and copy the checksum from gradle.org/release-checksums.
  CI validates the wrapper jar (`gradle/actions/wrapper-validation`).
- **Java 25 needs Gradle 9.1.0 or newer** to run on and to build with. Check the compatibility table
  when changing either.
- **Versions live only in `gradle/libs.versions.toml`.** Build files use `libs.*` accessors and
  `version.ref`, never a literal version. A catalog only supplies coordinates and versions; it does not
  change resolution, so use a platform (BOM) when versions must align.
- **A new library needs a reason in `docs/design.md`** (what it replaces, why plain Java is not
  enough). Prefer the JDK. No Spring or web dependency in `iso`, `switch`, `issuer-sim`, `acquirer-sim`.
- **Toolchain, not source compatibility:** `java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }`.
  Do not set `sourceCompatibility`/`targetCompatibility`. Use `options.release = 25`.
- Compiler flags `-Xlint:all -Werror` stay on. Fix the warning, do not remove the flag. A narrow
  `@SuppressWarnings` needs a comment.
- Error Prone must run on JDK 21 or newer and needs `--add-exports`/`--add-opens` flags for
  `jdk.compiler`; use the `net.ltgt.errorprone` plugin, which supplies them. Confirm each tool supports
  JDK 25 before adding it (T02).
- Configuration cache is the preferred mode in Gradle 9 but not yet the default. Enable it in
  `gradle.properties` once the build passes with it, and keep custom tasks compatible.
- Shared build logic goes in `buildSrc` or convention plugins (`build-logic`), not copied between modules.
- Dependency versions that download plugins or tools pin an exact version. No `+`, no `latest`.
- Build output stays out of git (`build/`, `.gradle/`).
- Tests run with `useJUnitPlatform()`, UTC (`-Duser.timezone=UTC`), and print failure details.
