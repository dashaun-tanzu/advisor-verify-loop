# advisor-verify-loop: automated Spring Boot upgrades, verified on Cloud Foundry

[![CI](https://github.com/dashaun-tanzu/advisor-verify-loop/actions/workflows/ci.yml/badge.svg)](https://github.com/dashaun-tanzu/advisor-verify-loop/actions/workflows/ci.yml)
[![License: Apache-2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
![Java 25](https://img.shields.io/badge/Java-25-orange)
![Spring Boot 4.2](https://img.shields.io/badge/Spring_Boot-4.2-6db33f)

**advisor-verify-loop** is a Spring Boot command-line application that upgrades a fleet
of Spring Boot repositories with
[Spring Application Advisor](https://techdocs.broadcom.com/us/en/vmware-tanzu/spring/tanzu-spring/commercial/spring-tanzu/app-advisor),
proves each upgrade works, and ships it. In one pass it opens upgrade and patch pull
requests, builds each one with Maven, compares CVEs before and after with Trivy, deploys
the result to a throwaway Cloud Foundry space, runs a smoke test, reports everything on
the pull request, and (when you allow it) merges green pull requests and promotes the
verified build to production.

Documentation site: <https://dashaun-tanzu.github.io/advisor-verify-loop/>

## Contents

- [What it does](#what-it-does)
- [Measured results](#measured-results)
- [Quick start](#quick-start)
- [Configuration](#configuration)
- [Command-line flags](#command-line-flags)
- [Safety model](#safety-model)
- [Bundled Advisor mappings](#bundled-advisor-mappings)
- [FAQ](#faq)
- [Contributing, security, license](#contributing-security-license)

## What it does

For every repository in the GitHub organizations or GitLab groups you name, one pass runs
these stages in order:

1. **Open.** Runs `advisor upgrade-plan apply --squash-all` and then `advisor patch apply`
   on a fresh `advisorbot/upgrade-*` or `advisorbot/patch-*` branch, and opens an
   `[AdvisorBot]` pull request. Stale bot pull requests (older than 24 hours by default)
   are closed and replaced. Unmapped dependencies are handled by generating custom Advisor
   mappings in a shared mapping store.
2. **Verify.** Checks out the pull request in the same clone and runs `mvn clean verify`.
   While Cloud Foundry stages the new jar, Trivy scans it and the merge-base baseline jar
   in parallel. The jar is pushed to a throwaway space with the JRE pinned from the class
   file version, so the first start already uses the right Java.
3. **Smoke test.** Polls `/actuator/health`, then runs the repository's own `smoke` Maven
   profile against the deployed route when the project declares one.
4. **Report.** Posts one pull request comment with a stage table, the deploy route, and a
   CVE comparison (closed, introduced, still present), and sets a commit status.
5. **Merge** (opt-in). Squash-merges pull requests with a green verdict. A pull request
   that cannot merge gets a comment and stays open for a human.
6. **Promote** (opt-in). Copies the verified Cloud Foundry droplet into your production
   space and restarts the app, falling back to `cf push -f manifest.yml` when droplet
   promotion is unavailable. The verification space is then deleted.

A green verdict means build, deploy, and smoke test all passed. The CVE comparison is
informational and never blocks a merge.

Repositories run concurrently. Local CPU work (Advisor and Maven) and Cloud Foundry work
have separate concurrency limits, and every pass is idempotent: a pull request whose head
commit was already verified is skipped.

## Measured results

A dry run on 2026-12-14 against eight public Spring Boot 2.7.0 services upgraded each one
to Spring Boot 4.2.0 and Spring Cloud 2026.0.0.1 in 2 minutes 59 seconds of wall time.

| Service | CVEs closed | CVEs introduced | Still present |
|---------|------------:|----------------:|--------------:|
| API gateway | 149 | 1 | 0 |
| Each of 6 domain services | 144 | 1 | 0 |
| Eureka server | 144 | 1 | 1 |

## Quick start

### Prerequisites

| Tool | Why |
|------|-----|
| Java 25 | runs the loop (`sdk env` picks up `.sdkmanrc`) |
| `git`, `mvn` | clone and build the target repositories |
| `advisor` | the Spring Application Advisor CLI, distributed with Tanzu Spring |
| `gh` (or `glab`) | open, comment on, and merge pull requests; run `gh auth login` once |
| `trivy` | CVE scanning |
| `cf` | Cloud Foundry deploys; run `cf login` once (skip for `--dry-run`) |

### Build

```sh
./mvnw verify
```

### First run: dry run

A dry run clones, runs Advisor, builds, and scans. It never pushes to Cloud Foundry and
never writes to a pull request or branch.

```sh
java -jar target/advisor-verify-loop.jar --orgs=my-org --dry-run
```

### Verify and report

With the defaults, a live run opens and verifies pull requests and reports on them. It
does not merge and does not touch production.

```sh
java -jar target/advisor-verify-loop.jar --orgs=my-org --repos=my-service
```

### Full loop

```sh
java -jar target/advisor-verify-loop.jar --orgs=my-org \
  --loop.merge=true \
  --prod.enabled=true --prod.org=my-prod-org --prod.space=prod
```

The console shows only an activity table (`ORG/REPO | ACTIVITY | STATUS`). Diagnostics go
to `.workspace/advisor-verify.log` (override with `ADVISOR_VERIFY_LOG`). Exit codes: `0` clean, `1` completed with
failures, `2` could not start.

## Configuration

All settings live in [`application.yml`](src/main/resources/application.yml) under
`advisor`, `verify`, `loop`, `prod`, `cf`, `scan`, and `smoke`, and each can be overridden
with `--key=value`, environment variables, or an `application.yml` in `./config/`.

The `demo` profile ([`application-demo.yml`](src/main/resources/application-demo.yml))
holds the settings used for the public demo fleet: merge and promote enabled, a dated
`demo/{date}` base branch, and an ARM64 JRE floor of 25. Run it with
`--spring.profiles.active=demo`.

## Command-line flags

| Flag | Effect |
|------|--------|
| `--orgs=a,b` / `--groups=x,y` | GitHub organizations or GitLab groups to process (required) |
| `--repos=one,two` | restrict the pass to named repositories |
| `--dry-run` | Advisor, build, and scan only; no Cloud Foundry, no pull request or branch writes |
| `--loop.merge=true` | squash-merge pull requests with a green verdict |
| `--prod.enabled=true --prod.org=O --prod.space=S` | promote merged builds to production (org and space are required) |
| `--base-branch=demo/{date}` | target a disposable dated branch created from `main` and set as the default branch (default: each repository's own default branch) |
| `--staleness=1h` | replace bot pull requests older than this (default `24h`) |
| `--cf.expected-target=https://api.sys.example.com` | refuse to start unless `cf` targets this API |
| `--cf.jre.min-version=25` | floor for the pinned JRE version |
| `--smoke.enabled=false` | gate on build and deploy only; the report marks smoke as skipped |
| `--verify.skip-private=false` | include private repositories (skipped by default) |
| `--advisor.no-op-cache-ttl=PT0S` | disable the 30-minute cache of verified no-op plans |
| `ADVISOR_OTEL_ENABLED=true` | export OpenTelemetry traces and metrics over OTLP |

## Safety model

- Merging and production deploys are off by default. A first live run only opens,
  verifies, and reports.
- Enabling production without `prod.org` and `prod.space` stops the run before it starts.
- The bot closes only pull requests it opened, never force-pushes, and leaves any pull
  request it cannot merge open with an explanation.
- The application never logs in to Cloud Foundry. It copies the session from your
  `cf login` into a private `CF_HOME` per repository, and checks the session (and the
  expected API, when set) before any live run.
- Verification spaces are named after the branch and deleted after the pass. Spaces left
  by earlier passes whose pull request has closed are reaped.

## Bundled Advisor mappings

[`src/main/resources/advisor-mappings/`](src/main/resources/advisor-mappings) ships
override mappings that are copied into `.workspace/mappings/` at startup without
overwriting your own files:

- `spring-cloud-release.json`, `spring-cloud-commons.json`, `spring-cloud-netflix.json`
  extend Spring Cloud through `2026.0.x` / `5.1.x` for Spring Boot `4.2.x`.
- `spring-cloud-gateway.json` migrates deprecated gateway starters (for example
  `spring-cloud-starter-gateway` to `spring-cloud-starter-gateway-server-webflux`) and
  `spring.cloud.gateway.*` properties to `spring.cloud.gateway.server.webflux.*`.
- `java.json` updates Cloud Foundry `manifest.yml` files during Java upgrades
  (`JBP_CONFIG_OPEN_JDK_JRE` and `BP_JVM_VERSION`).

## FAQ

### What is advisor-verify-loop?

A Spring Boot 4 command-line application that automates the full Spring Boot upgrade
cycle for many repositories: Spring Application Advisor opens the upgrade pull request,
and the loop builds it, scans it for CVEs, deploys it to Cloud Foundry, smoke tests it,
reports on the pull request, and optionally merges and deploys it to production.

### How is this different from Dependabot or Renovate?

Dependabot and Renovate bump version numbers. Spring Application Advisor runs OpenRewrite
recipes that also migrate code, configuration properties, and build files across major
versions (for example Spring Boot 2.7 to 4.x and `javax` to `jakarta`). advisor-verify-loop
adds the evidence: a real deploy, a smoke test, and a before-and-after CVE count on every
pull request.

### Can it upgrade Spring Boot 2.7 to Spring Boot 4?

Yes. Advisor applies the whole upgrade plan in one squashed step. The measured run above
took eight Spring Boot 2.7.0 services to Spring Boot 4.2.0 with Spring Cloud 2026.0.0.1.

### Do I need Cloud Foundry?

Only for the deploy, smoke, and promote stages. `--dry-run` runs Advisor, the Maven build,
and the Trivy comparison without Cloud Foundry.

### Does it support GitLab?

Yes. Pass `--groups=` instead of (or with) `--orgs=`; it uses the `glab` CLI.

### Does it support Gradle?

Not yet. Advisor can upgrade Gradle projects, but the verify stage builds with Maven, so
a Gradle repository fails verification today. Maven support is complete.

### Will it merge pull requests or deploy without my permission?

No. Merging (`loop.merge`) and production deploys (`prod.enabled`) are both off by
default and must be turned on explicitly.

### How are CVEs counted?

Trivy scans the pull request's jar and the merge-base jar with `trivy rootfs`. Findings
are paired on vulnerability ID and package name, then grouped as closed, introduced, or
still present. Unfixed vulnerabilities are included so the report reflects what ships.

### Which Java version does the deployed app run on?

The JRE is pinned from the compiled class file version, with an optional floor
(`cf.jre.min-version`). Both `JBP_CONFIG_OPEN_JDK_JRE` and `BP_JVM_VERSION` are set before
the first start, so classic and Cloud Native Buildpacks lifecycles agree.

### Is Spring Application Advisor free?

Spring Application Advisor is part of Tanzu Spring. You need access to the `advisor` CLI
to run the open stage.

## Contributing, security, license

- [CONTRIBUTING.md](CONTRIBUTING.md) explains how to build, test, and propose changes.
- [SECURITY.md](SECURITY.md) explains how to report a vulnerability privately.
- [CHANGELOG.md](CHANGELOG.md) lists notable changes.
- Licensed under the [Apache License 2.0](LICENSE).
