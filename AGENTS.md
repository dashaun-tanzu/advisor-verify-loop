# AGENTS.md

Guidance for AI coding agents and human contributors working in this repository.
If `AGENTS.local.md` exists next to this file, read it too: it holds machine-specific
notes that are never committed.

## Project

`advisor-verify-loop` is a Spring Boot command-line application. One pass, per
repository: open Spring Application Advisor upgrade and patch pull requests, verify each
one (Maven build, Trivy CVE delta against the merge base, deploy to a throwaway Cloud
Foundry space, smoke test), report on the pull request, optionally merge green pull
requests, and optionally promote the verified droplet to production.

- Java 25, Spring Boot 4.2, Maven wrapper (`./mvnw`). `.sdkmanrc` pins the JDK.
- Package `dev.dashaun.advisor.verifyloop`; artifact `advisor-verify-loop`.
- External tools are invoked as processes through `process.CommandRunner`: `git`, `mvn`,
  `advisor`, `gh`/`glab`, `trivy`, `cf`. Tests fake the runner; no test needs the tools.

## Build and test

```sh
./mvnw verify
```

Context tests run the `ApplicationRunner`. Every `@SpringBootTest` must set
`verify.orgs=` and `verify.dry-run=true` so a test never starts a real pass.

## Layout

| Package | Responsibility |
|---------|----------------|
| `advisor` | Advisor CLI calls, error classification, build-config artifacts |
| `mapping` | custom mapping store, isolated snapshots, bundled mappings |
| `pipeline` | `Pipeline` (one pass), `RepoProcessor` (one repository), `StageCoordinator` (local vs CF concurrency), `NoOpCache` |
| `verify` | `PrVerifier`, `VerifyReport` (PR comment and status), `VerifyState` (head-sha gate) |
| `build`, `scan`, `smoke`, `cf` | Maven build, Trivy delta, health and smoke checks, Cloud Foundry |
| `forge`, `github`, `gitlab`, `git` | pull requests, statuses, merges, branches |
| `ui` | the console activity table (the only stdout) |

## Rules

- Public defaults stay safe: `loop.merge=false`, `prod.enabled=false`, smoke checks on,
  no expected CF target, no default orgs. Demo settings belong in
  `application-demo.yml`. `ApplicationContextTest.public_defaults_are_safe` pins this.
- A disabled smoke check is reported as skipped, never as passed.
- The bot closes only pull requests it opened and never force-pushes. A pull request
  that cannot merge gets a comment and stays open.
- The application never runs `cf login`. It seeds a private `CF_HOME` per repository
  from `cf.config-source`.
- `verify.bot-prefix` and `verify.branch-prefixes` must equal `advisor.bot-prefix` and
  `advisor.branches.*-prefix`; `ApplicationContextTest` pins both.
- Pin Jackson through BOM properties (`jackson-bom.version`, `jackson-2-bom.version`),
  never with an inline `<version>` on `jackson-databind`.
- Do not name customers or internal hosts in code, docs, tests, or commit messages. Use
  `example.com` hosts in tests.

## Pipeline facts worth knowing

- Advisor's authoritative signal is the content of `.advisor/errors/`, not its exit
  code. "No upgrade plans available" is matched exactly.
- Each worker runs Advisor against its own `MappingSnapshots` copy; generated mappings
  are published atomically with optimistic revision checks.
- Advisor custom mappings require every `params` value to be a string, and reject
  `"repositoryUrl": null` (omit the field instead).
- Trivy must use `rootfs`. `trivy fs` exits 0 with an empty report for a jar.
- The baseline is the merge base, built once per repository and cached; findings pair
  on `(VulnerabilityID, PkgName)`. A scan failure removes the comment section and
  changes nothing else.
- The JRE is derived from the class file major version, never from the manifest's
  `Build-Jdk-Spec`. Both `JBP_CONFIG_OPEN_JDK_JRE` and `BP_JVM_VERSION` are set between
  `cf push --no-start` and `cf start`.
- A verification deploy sets `EUREKA_CLIENT_ENABLED=false` so a blocked registry cannot
  hold startup past the health-check timeout. Production deploys keep discovery on.
- `cf push --random-route` appends up to 26 characters to the host label, so the
  verification app name is short and fixed (`verify`).

## Writing style for docs and comments

Plain, specific sentences. No em dashes. Prefer one clear sentence to a slogan.
