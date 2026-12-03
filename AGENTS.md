# HurriCache documentation and examples

This repository contains the HurriCache guides and runnable examples. The server and the Java, Go, and Python client SDKs live in separate repositories.

## Repository map

- `README.md` is the main documentation index. `getting-started/`, `datatypes/`, `redis-mapping/`, `migration/`, and `error-handling/` cover getting started and day-to-day client use.
- `cluster-client/`, `consistency/`, `lifecycle/`, `performance/`, `server-config/`, `tls/`, and `operations/` cover client routing, guarantees, configuration, and operations.
- `clients/` and `proto/` contain parallel copies of the bilingual gRPC client-developer guide. The copies differ only in the relative link to the grpcurl walkthrough. Check both directories when changing shared protocol behavior.
- `patterns-and-recipes/` contains the bilingual recipe catalog. The two language versions share runnable examples under `examples/python/<recipe>/` and `examples/go/<recipe>/`, with connection helpers under `clients/`.
- `cluster-compose/` contains a three-node Compose demo with Prometheus and Grafana. `generate_configs.py` writes the node and Prometheus YAML into the bind-mounted `configs/` directory. Grafana reads dashboard JSON from `dashboards/` and provisioning YAML from `grafana/provisioning/`.
- `charging-emulator/` is a Maven project that compares HurriCache CAS with PostgreSQL conditional updates under a telecom charging workload.

## Editing guides and examples

- Update the English and Russian versions together for changes to behavior, examples, or configuration. Keep each section's naming convention, such as `_en.md` and `_ru.md` in the guides and `.en.md` and `.ru.md` in the recipe catalog. Update the relevant index and relative links when adding, moving, or renaming a page.
- Verify API names, signatures, status codes, defaults, and guarantees against the relevant SDK or server version when changing technical claims. Preserve the distinctions between data TTL in milliseconds, lock TTL in seconds, and the stability window. Keep standalone and cluster behavior explicit where it differs.
- Keep recipe prose, Mermaid diagrams, snippets, and runnable Python and Go examples aligned. Reuse the shared connection helpers and their `HURRICACHE_*` environment settings. Link ownership recipes to the matching language's preamble in `patterns-and-recipes/ownership/`.
- For Compose changes, review the generator and checked-in YAML together. Cross-check node addresses, ports, and Prometheus targets. For monitoring changes, keep the dashboard queries and data source UID aligned with the metrics and provisioning config. Preserve LF line endings in shell scripts for Bash and the Linux containers.

## Validation

Run the checks relevant to the change. The repository has component-specific entry points.

- **Markdown** — Check changed relative links and anchors. Preview changed tables, fenced code blocks, and Mermaid diagrams. Compare the affected sections in both languages.
- **Compose and monitoring** — From the root, run `docker compose -f cluster-compose/docker-compose.yml config --quiet`. Parse changed YAML and dashboard JSON. The Compose init service rewrites the bind-mounted configs, so use a disposable copy if testing config generation or starting the stack.
- **Python recipes** — Install the HurriCache Python SDK and the dependencies in `patterns-and-recipes/clients/python/requirements.txt`. Run the changed recipe with `python main.py` from its example directory against a disposable HurriCache instance. For a syntax-only check, compile the changed source with Python's `compile()` without importing it or writing bytecode.
- **Go recipes** — From `patterns-and-recipes/examples/go/`, run `go test ./...` to compile the examples and `go run ./<recipe>` to exercise a changed recipe against a disposable instance. Use the Go version specified in that module's `go.mod`. Both recipe Go modules currently expect a local SDK checkout at `/ext/hurricache-go-client` via `replace`.
- **Charging emulator** — Run `mvn -f charging-emulator/pom.xml compile` after installing the HurriCache Java client SNAPSHOT into the local Maven repository. See `charging-emulator/README.md` for the launchers. Use disposable backends for live runs. The PostgreSQL launcher drops and recreates the `accounts` table during provisioning, and the HurriCache launcher removes benchmark balance keys after the run unless `--keep-data` is set.
- Run `git diff --check` and review the changed files for accidental generated configs, build output, or Python bytecode.
