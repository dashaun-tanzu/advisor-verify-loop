# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses
[Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added

- First public release: Spring Application Advisor upgrade and patch pull requests,
  Maven verification, Trivy CVE delta against the merge base, Cloud Foundry
  verification deploys with JRE pinning, smoke tests, pull request reports, opt-in
  squash merge, and opt-in droplet promotion to production.
- `demo` Spring profile with the settings used for the public demo fleet.
- Startup check that refuses to run when `prod.enabled=true` lacks `prod.org` or
  `prod.space`.

### Changed

- Safe public defaults: merge and production deploy are off, smoke checks are on, no
  default organizations, no expected Cloud Foundry target, base branch is each
  repository's default branch, JRE floor is the detected version.
- A disabled smoke check is reported as "skipped (disabled)" instead of "passed".
