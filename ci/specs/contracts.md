# Dagger contracts

## Callable interface

`dagger functions` and `dagger call <command> --help` own the commands and arguments. Two results cross other owners:

- `verify-cached` returns the updated [Actions snapshot](operational.md#actions-cache) only after every gate succeeds.

- `release-version` output must stay within the Unraid template's WUD tag filter, or the NAS never sees the release.

[Gate scope and publication checks](operational.md#select-and-check).

## Consumed boundaries

| Dependency | Protocol / interface | Definition or constraint |
| --- | --- | --- |
| Git checkout | Git CLI | Requires `.git` and baseline ancestry; missing merge-base falls back to the root commit |
| Dagger engine | GraphQL through CLI / SDK | [Module registration](../../dagger.json) |
| Container registries | OCI / HTTPS | Runtime target: `linux/amd64`; [Dockerfile](../../containers/photography/Dockerfile) |
| GHCR | OCI / HTTPS: `ghcr.io/cosminci/album-layout-studio:<version>` | Dagger Secret authentication |
