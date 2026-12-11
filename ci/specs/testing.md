# Dagger testing

## What the automated tests prove

Selection tests change with the path mapping: an all-component build cannot detect a path that selective verification wrongly ignores.

Version tests prove the [release format](contracts.md#callable-interface), not registry publication. Verification-wrapper tests use real Git repositories and subprocesses but do not execute the Dagger engine.

## Evidence limits

[Vitest configuration](../../.dagger/vitest.config.ts) excludes the module entrypoint, build constants and container hooks from coverage. Passing policy coverage therefore does not prove Git mounting, dependency installation, image assembly or publication.

Validate changed container hooks by executing the affected gates against the committed candidate. A successful application gate proves that build path, not unexecuted hooks; image assembly needs a build, and publication needs an authorized registry operation.

Use the shared [test nomenclature](../../specs/testing.md#nomenclature). Keep individual command results in change evidence rather than this document.
