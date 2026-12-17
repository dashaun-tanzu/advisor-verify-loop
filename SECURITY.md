# Security policy

## Reporting a vulnerability

Please report security issues privately through
[GitHub private vulnerability reporting](https://github.com/dashaun-tanzu/advisor-verify-loop/security/advisories/new).
Do not open a public issue for a suspected vulnerability.

Include the version or commit, the configuration involved, steps to reproduce, and the
impact you observed. You should receive an acknowledgement within a few business days.

## Supported versions

Only the latest commit on `main` receives fixes.

## Scope notes

advisor-verify-loop runs external CLIs (`git`, `advisor`, `gh`, `glab`, `trivy`, `cf`)
with the credentials of the user who starts it, and can merge pull requests and deploy
to Cloud Foundry when those stages are enabled. Run it with an account whose permissions
match what you intend it to do.
