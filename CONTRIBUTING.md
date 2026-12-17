# Contributing

Thanks for helping improve advisor-verify-loop.

## Before you start

- For anything larger than a small fix, open an issue first so the approach can be
  agreed before you spend time on it.
- Read [AGENTS.md](AGENTS.md). It lists the project's rules and the pipeline facts that
  tests depend on.

## Build and test

You need Java 25. With SDKMAN, `sdk env` in the repository root installs and selects the
pinned JDK.

```sh
./mvnw verify
```

The tests fake every external tool, so `git`, `advisor`, `trivy`, `cf`, and `gh` are not
required to run them.

## Pull requests

- Keep each pull request focused on one change and include tests for behavior changes.
- Keep the public defaults safe (see AGENTS.md). Demo-only settings go in
  `application-demo.yml`.
- Update README.md and CHANGELOG.md when behavior or flags change.
- CI must pass before review.

## Code style

Follow the formatting of the surrounding code (tabs, Spring-style Javadoc). Never use
real customer names or internal hostnames in code, tests, or docs.

By contributing, you agree that your contributions are licensed under the Apache
License 2.0.
