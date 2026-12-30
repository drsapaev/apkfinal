# AGENTS.md

Android-клиент (`apkfinal`) для backend `drsapaev/final`.
Стек (источник истины — `gradle/libs.versions.toml` и `app/build.gradle.kts`):
Kotlin 2.1.0, AGP 8.13.0, Gradle 9.3.1, JDK 17, `compileSdk`/`targetSdk` 36, `minSdk` 24,
Jetpack Compose (BOM 2025.04.00, Material 3), Hilt 2.56.2 (KSP),
Room 2.7.0 (схема v11) + SQLCipher 4.6.0, Retrofit 2.12.0 + OkHttp 4.12.0 + Moshi 1.15.2,
WorkManager 2.9.1, Timber 5.0.1, JUnit 4 + Robolectric 4.14.1 + mockk + MockWebServer + Roborazzi.

## Архитектура

- Пакет: `com.aistudio.clinicsystem` (`app/src/main/java/com/aistudio/clinicsystem/`).
- Слои: `data/` (`api`, `db`, `mapper`, `outbox`, `realtime`, `repository`, `session`),
  `domain/` (`model`, `repository`, `usecase/auth`), `di/`, `ui/` (`components`, `navigation`, `screens`, `theme`, `viewmodel`), `utils/`.
- Точки высокой связности (править осторожно): `ClinicRepository.kt` (2723 LOC), `StaffScreen.kt` (981),
  `StaffViewModel.kt` (792), `ClinicWebSocketClient.kt` (712), `AuthRepository.kt` (640), `PatientViewModel.kt` (530).

## Доменные инварианты (зафиксированы тестами и `PLAN.md`)

1. **Маршрут записи определяется владельцем, без API-fallback** (`OutboxRouting.kt`, `OutboxTypes.kt`):
   - Пациент (`CREATE_APPOINTMENT_SELF`, `OWNER_PATIENT`) → только `POST api/v1/mobile/appointments/book`.
   - Сотрудник (`CREATE_APPOINTMENT_STAFF`, `OWNER_STAFF`) → только `POST api/v1/appointments/`.
   - `UPDATE_STATUS` с `actor=SELF` и `status=CANCELLED` → `mobile/appointments/cancel`; остальное → `PUT api/v1/appointments/{id}`.
   - Формат payload `UPDATE_STATUS`: `<serverId>|<status>|<notes>|<localUuid>|<actor>` (старые строки без 5-го сегмента трактуются как `STAFF`).
   - Серверный отказ никогда не порождает повторную операцию на другом маршруте.
2. **Честная классификация HTTP и 3 состояния записи** (`AppointmentWriteOutcome.kt`, `OutboxRouting.isRetriableHttp`):
   - `403`, `409`, `422` — это `Rejected`, не «нет сети».
   - Retriable HTTP: `500..599`, `401`, `408`, `429` (остаются `QUEUED` в outbox).
   - Исходы: `Confirmed` / `Queued` / `Rejected` (и `CancelledLocally` для ещё не синхронизированной записи).
   - После успешного replay/подтверждения статуса сбрасывать `syncState`. Локальные черновики не уничтожать при `409`/`403`/`422`.
3. **Маппинг статусов только через `ServerStatusMapper`**:
   `PENDING↔scheduled`, `APPROVED↔confirmed`, `COMPLETED↔completed`, `CANCELLED↔cancelled`.
4. **Анализы ≠ медкарты, EMR v2 RBAC** (`EmrAccessPolicy.kt`, `MedicalRecordWriteOutcome.kt`):
   - `lab_results` никогда не рендерятся как диагноз/назначение.
   - Писать в `POST api/v1/emr/{visit_id}` могут только `ADMIN`, `SUPERADMIN` и роли семейства `DOCTOR` (`EmrAccessPolicy.canAttemptEmr`).
   - Заметки других ролей/без визита остаются явными локальными черновиками (`serverId == null`). Авто-подписание запрещено.
5. **Очередь — только через сервер** (`QueueRegistrationOutcome.kt`, `ClinicDatabase.kt`):
   - Отказ сервера не создаёт локальный «живой талон».
   - Идентичность очереди: `(specialistId, queueId, day)`.
   - Замена кэша и переупорядочивание — только в рамках своего специалиста (`deleteBySpecialist`); ошибка запроса по одному специалисту не очищает чужие очереди.
6. **Realtime / WebSocket** (`ClinicWebSocketClient.kt`, `RealtimeManager.kt`):
   - Backend `/ws/queue` требует query-параметры `department` и `date` (комната `specialist_{id}::{date}`).
   - Частичные события очереди (`partialQueueEvents`) требуют REST-догона и не означают пустую очередь.
   - После (ре)коннекта срабатывает `recoveryEvents` для recovery sync.

## Безопасность, PHI, Room и ограничения платформы

- **Логирование:** запрещены `android.util.Log.*`, `print`, `println` — использовать `Timber` (detekt `ForbiddenImport`/`ForbiddenMethodCall`; исключения только `ReleaseTree.kt` и `ClinicSystemApplication.kt`).
- **БД Room + SQLCipher:**
  - БД fail-closed при `null` passphrase, режим `WRITE_AHEAD_LOGGING`, без `fallbackToDestructiveMigration` (включая downgrade).
  - При любом изменении схемы: поднять `version` в `ClinicDatabase`, добавить `Migration` в `Migrations.kt` и `Migrations.ALL`, сгенерировать и закоммитить JSON-схему (`:app:kspDebugKotlin`), обновить `MigrationTest.kt`.
- **Android API level:** `minSdk = 24` — избегать `java.time` без desugaring (использовать `java.text.SimpleDateFormat` и т.п., иначе `lintRelease` падает на `NewApi`).
- **Сетевая безопасность:** release `network_security_config.xml` запрещает cleartext; debug разрешает `10.0.2.2`, `localhost`, `127.0.0.1`. `allowBackup="false"`.
- **Локализация:** `values/` (ru, default), `values-en/`, `values-uz/`. В `app/build.gradle.kts` `warning += "MissingTranslation"` (Kotlin DSL принимает одиночную строку) — долг по переводам не блокирует сборку, но `NewApi` и прочие ошибки lint фатальны.
- **Секреты и release-конфигурация:** не коммитить keystore/URL/пинны. Если не заданы `-Pclinic.baseUrl` / `-Pclinic.wsUrl`, `BuildConfig` получает `INVALID.unset-base-url.example`. Release-флаги CI проверяют отсутствие `example.com`, `INVALID` и `"UNSET"` пиннов.

## Оставшийся техдолг (проверено по исходникам)

- **Room schemas:** `version = 11`, в `Migrations.ALL` 7 миграций (`4→5` .. `10→11`), закоммичены `4.json`, `9.json`, `10.json`, `11.json`; исторические схемы `5.json`–`8.json` отсутствуют (исходные коммиты: v5 `35bad84`, v6 `bbdb4b1`, v7 `7542ee4`, v8 `b9c13a7`).
- **Instrumentation / Hilt:** `hilt-android-testing` выровнен до `2.56.2` (`libs.hilt.android.testing`), подключён `kspAndroidTest` (`libs.hilt.compiler`) и добавлен smoke-тест `HiltInjectionSmokeTest`; `continue-on-error: true` на CI job `instrumentation` стоит снимать только после зелёного прогона эмулятора в CI.
- **detekt:** в `app/build.gradle.kts` стоит `ignoreFailures = true` и подключён `app/detekt-baseline.xml`; после проверки в CI можно переключить `ignoreFailures = false`.
- **Hilt DI:** `ClinicDatabase.getDatabase(context)` удалён; создание SQLCipher БД вынесено в `AppModule.provideClinicDatabase` (исключение `SpreadOperator` в `config/detekt.yml` обновлено на `di/AppModule.kt`).
- **Cert pinning и token refresh:** `ApiClient.refreshOkHttpClient` (shared, с `CertificatePinningConfig`) и `ClinicWebSocketClient` используют pinning; `TokenAuthenticator` вызывает `sessionRepository.onTokensRefreshed(...)`.
- **ReleaseTree / startup / CI:** `PHONE_REGEX` покрывает `+7\d{10}` и `+998\d{9}`; `SessionRepository.restoreSession()` больше не использует `runBlocking`; `release.yml` декодирует base64 `KEYSTORE_PATH` во временный файл с очисткой `if: always()` и использует `-Pclinic.unitTestCoverage=false`.

## PR и процесс

- Ветка `main`: PR + squash-merge (linear history), обязательные чеки `lint`, `unit-test`, `release-smoke`.
- Conventional commits: `<type>(<scope>): <subject>` (scopes: `auth`, `ws`, `dto`, `api`, `db`, `staff`, `patient`, `ci`, `i18n`, `detekt`, `logging`); для аудита указывать ID (`P0-1`, `High-3`, ...).
