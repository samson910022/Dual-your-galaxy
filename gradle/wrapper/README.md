# Gradle wrapper (distribution pinned to 8.7).

This directory holds the committed Gradle wrapper:

- `gradlew` / `gradlew.bat` launch scripts.
- `gradle-wrapper.jar` (the committed wrapper jar is the official Gradle 8.13
  wrapper jar; the distribution itself is pinned to Gradle 8.7 in
  gradle-wrapper.properties; its integrity is checked via distributionSha256Sum,
  the checksum verified against the gradle.org release-checksums page, not by
  upgrade rituals) +
  `gradle-wrapper.properties` pointing at the pinned `gradle-8.7-bin.zip` distribution.

Build and CI always invoke `./gradlew`, so the Gradle version is fixed
regardless of what is preinstalled on the runner. `gradle/actions/setup-gradle`
in CI only adds caching around the wrapper invocation; regenerate with
`gradle wrapper --gradle-version 8.7` if the pinned version ever changes.
Regenerating replaces the jar and both launch scripts, so update the three
sha256 pins in scripts/verify-wrapper.sh in the same change. It also rewrites
gradle-wrapper.properties: re-check distributionUrl, distributionSha256Sum and
networkTimeout afterwards. See docs/ARCHITECTURE.md for why the 8.13 jar /
8.7 distribution skew is acceptable.
