@klboke — synced with trunk, renumbered the migrations and fixed the final-release-vs-RC finding.

## Trunk sync
Merged current `upstream/main` (tip `8686d9df`, which is past the review tip `ba2b2c62`) into `feat/arch-repository`. Conflicts in 8 files were resolved by keeping both features: trunk's Docker group `writableMember` (#710) plus this branch's generic group write target (`group.writeRepository` + `GroupWriteTargetService`), trunk's `findByNames` batching, `issuedAt` tracking and `OnConflict` refactor in the raw writer, alongside the staged-bearer flow. The `GroupSettings` record now carries both `writableMember` and `writeRepository`; `groupAttributes()` persists both keys.

## Migration renumbering
After the merge, trunk owns V74–V78 (V78 = `scan_content_event_priority`, which collided with the carried staging V78). Renumbered in both persistence/mysql and persistence/postgresql:
- `V78__multi_repo_staging.sql` → **V79**
- `V79__staging_group_change.sql` → **V80**
- `V80__arch_signing_key.sql` → **V81** (this branch's own migration)
- `LATEST_MIGRATION = 81` in `MySqlV29MigrationCompatibilityTest` and `PostgreSqlMigrationCompatibilityTest`
- Design docs updated (`multi-repo-staging-design.md`, `arch-repository-design.md`)

## Fix: final release ahead of its release candidate
`protocols/arch/spec/src/main/java/com/github/klboke/kkrepo/protocol/arch/ArchVersions.java` (the comparator flagged in your review): `compareSegments` used to return "older" as soon as one token list was exhausted, even when the other version continued with an alphabetic suffix, so `1.0rc-1` ranked ahead of `1.0-1` and a grouped `core.db` advertised only the RC. Now an exhausted list followed by an **alphabetic** continuation in the other version makes that other version the pre-release (`1.0-1` > `1.0rc-1`, matching pacman `vercmp`), while a numeric continuation (`1.0.1` vs `1.0`) still makes the longer version newer. Covered by a new `ArchDescTest` ordering test and a new `ArchServiceTest` group-database case asserting the generated group advertises `1.0-1`, not `1.0rc-1`.

## Tests (Maven 3.10.2, JDK 25.0.5.10002, one focused run at a time)
- `mvn -pl protocols/arch/spec -am -Dtest=ArchDescTest ... test` — **4/4 pass** (includes the new ordering test)
- `mvn -pl protocols/arch/runtime -am -Dtest=ArchServiceTest ... test` — **21/21 pass** (includes the new group-database selection test)
- `mvn -pl protocols/docker/runtime -am -Dtest=DockerAuthServiceTest ... test` — **14/14 pass**
- `mvn -pl protocols/docker/runtime -am -Dtest='DockerRegistryControllerTest,DockerGroupDeploymentTest' ... test` — **46/46 pass**
- `mvn -pl repository-catalog -am -Dtest=RepositoryFormatJsonTest ... test` — **3/3 pass**
- `mvn -pl management/repository -am -Dtest='RepositoryServiceTest,GroupWriteTargetServiceTest' ... test` — **108/108 pass**
- `mvn -pl management/repository,repository-catalog,persistence/jdbc,protocols/docker/runtime -am -DskipTests compile` — **BUILD SUCCESS**

## Not run
Docker Desktop was not running on this machine (start attempt from the shell did not bring the daemon up), so the Testcontainers migration suites — `MySqlV29MigrationCompatibilityTest` and `PostgreSqlMigrationCompatibilityTest` (including their new V78 resume case) — could **not** be executed locally. The migration files were verified LF (no CRLF checksum drift) and the renumbering keeps the chain contiguous above trunk; the two suites still need a container-enabled run.

Pushed as `8d129a60` on `feat/arch-repository`.
