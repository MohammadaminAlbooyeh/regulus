# Guava constraint

**Decision**: constrain `com.google.guava:guava` to `33.7.2-jre` in the Regulus BOM.

**Why**: the advisory (CVE-2026-102554) is fixed from 33.7.2, and Maven Central publishes `33.7.2-jre`.

**Alternatives**: `33.8.0-jre` also has the fix; the first fixed release is the smaller step from
`33.5.0-jre`. Keeping the baseline entry was not needed once a fixed `-jre` release was confirmed.
