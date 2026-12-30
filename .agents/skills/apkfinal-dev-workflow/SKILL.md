---
name: apkfinal-dev-workflow
description: Build, test, lint, Room migration, release verification, and backend contract checklist for the apkfinal Android client (drsapaev/apkfinal).
---

# apkfinal Development Workflow

Use this skill when building, testing, linting, adding Room migrations, or aligning API/WS contracts between `apkfinal` and `drsapaev/final`.

## Local verification commands

Run from `/home/antigravity/drsapaev/apkfinal` (JDK 17, Gradle 9.3.1):

```bash
# 1. Static analysis
./gradlew ktlintCheck --max-workers=2
./gradlew detekt --max-workers=2
# Note: detekt currently has ignoreFailures=true and detekt-baseline.xml in app/build.gradle.kts.
# Still review app/build/reports/detekt/ for any new violations.

# 2. Fast unit tests (matches CI unit-test job; avoids JaCoCo slowing Robolectric 3x)
mkdir -p /tmp/robolectric-tmp
./gradlew testDebugUnitTest --max-workers=4 -Pclinic.unitTestCoverage=false -Pclinic.maxTestForks=2

# 3. Single test class (faster iteration)
./gradlew testDebugUnitTest --tests "com.aistudio.clinicsystem.data.outbox.OutboxRoutingTest" -Pclinic.unitTestCoverage=false

# 4. Coverage report + gate (main branch CI behavior)
./gradlew testDebugUnitTest jacocoTestReport --max-workers=2
python3 .github/scripts/coverage-gate.py \
  app/build/reports/jacoco/jacocoTestReport/jacocoTestReport.xml \
  --min-overall 30 --min-package data:50 --min-package domain:50

# 5. Roborazzi screenshot verification (continue-on-error in CI; only greeting.png baseline committed)
./gradlew verifyRoborazziDebug --max-workers=2

# 6. Debug / Release smoke builds
./gradlew assembleDebug
./gradlew :app:assembleRelease --max-workers=2 \
  -Pclinic.baseUrl=https://staging.clinic.internal/ \
  -Pclinic.wsUrl=wss://staging.clinic.internal/ws/queue
./gradlew lintRelease --max-workers=2
```

> Do NOT omit `mkdir -p /tmp/robolectric-tmp` on Linux — `app/build.gradle.kts` sets `java.io.tmpdir=/tmp/robolectric-tmp` for all `Test` tasks.

## Adding a Room migration

1. Update entities/DAOs in `app/src/main/java/com/aistudio/clinicsystem/data/db/`.
2. Bump `version` in `ClinicDatabase` (`ClinicDatabase.kt`, currently `11`).
3. Add `MIGRATION_<N>_<N+1>` in `Migrations.kt` and append it to `Migrations.ALL`.
4. Export schema JSON: `./gradlew :app:kspDebugKotlin`.
5. Commit the generated JSON file under `app/schemas/com.aistudio.clinicsystem.data.db.ClinicDatabase/<N+1>.json`.
6. Update `app/src/test/java/com/aistudio/clinicsystem/data/db/MigrationTest.kt` (migration count and column/table assertions).

## Contract change checklist (`apkfinal` ↔ `drsapaev/final`)

1. Check endpoint path & ownership: patient (`MobileApiService.kt`, `/api/v1/mobile/*`) vs staff (`ApiService.kt`, `/api/v1/*`).
2. Keep `OutboxRouting` owner-based (no fallback across patient/staff routes).
3. Map all appointment statuses through `ServerStatusMapper` (`toServer` / `fromServer`).
4. Check `BackendDtoContractTest.kt` and `ServerStatusMapperTest.kt`.
5. For EMR v2 changes, verify `EmrAccessPolicy.canAttemptEmr` matches backend `EMR_V2_WRITE_ROLES` and `409 Conflict` preserves local drafts.
6. For WebSocket changes, verify `department` + `date` query params (`specialist_{id}::{date}`), snapshot vs partial handling (`partialQueueEvents` → REST catch-up), and `ClinicWebSocketClientTest.kt`.
7. Check `minSdk = 24` compatibility (no unguarded `java.time`).
8. If adding UI strings, place default Russian strings in `app/src/main/res/values/strings.xml` and note `values-en/` / `values-uz/` translation follow-up.

## Release build requirements

Release builds need Gradle properties `clinic.baseUrl`, `clinic.wsUrl`, `clinic.certPin1`, `clinic.certPin2` (and optional `clinic.privacyUrl`), plus env vars `KEYSTORE_PATH` (file path), `STORE_PASSWORD`, `KEY_PASSWORD`, optional `KEY_ALIAS` (defaults to `upload`).
Verify `app/build/generated/source/buildConfig/release/com/aistudio/clinicsystem/BuildConfig.java` contains no `example.com`, `INVALID`, or `"UNSET"`.
