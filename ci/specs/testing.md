# Dagger testing

## What the automated tests prove

Selection component tests prove path parsing, owner mappings, shared-infrastructure expansion, unrelated-path exclusion and canonical component order. Change these tests with the mapping: an all-component build cannot find a path that selective verification ignores incorrectly.

Version component tests prove UTC generation, correct calendar dates and the [release format](contracts.md#callable-interface). They reject mutable tags, padded date components, invalid times and trailing newlines; they do not prove registry publication.

Verification-wrapper tests use temporary Git repositories and subprocesses, with stubs for expensive build commands. They do not execute the Dagger engine.

They prove that host checks run for docs and that a stage failure stops execution. They also prove that the pre-push hook rejects a different outgoing revision or a dirty checkout.

## Limits

[Vitest configuration](../../.dagger/vitest.config.ts) replaces the Dagger SDK with a recording fake and includes all module source files. Module tests prove component dispatch, digest-pinned images, local-setup gate order and cache-volume transfer.

The module tests do not execute containers. Thus they do not prove Git mounting, dependency installation, shell fragments (for example, the backend coverage report), image assembly or publication.

Validate changed container hooks by executing the affected gates against the committed candidate. A passing application gate proves that build path, not unexecuted hooks; image assembly must have a build, and publication must have an approved registry operation.

Use the shared [test nomenclature](../../specs/testing.md#nomenclature). Keep individual command results in change evidence rather than this document.
