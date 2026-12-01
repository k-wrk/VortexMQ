# Contributing to VortexMQ

Thank you for your interest in contributing to **VortexMQ**! This project is open source under the **Apache License 2.0**.

## Prerequisites

- **JDK 21 LTS** (Eclipse Temurin or equivalent)
- **Git**
- Optional: **Docker** (for container smoke tests) and **uv** (`uvx zensical serve`) for editing documentation

## Local Development

Run VortexMQ locally in development mode (enables sample queues, Chaos Lab mock worker, and disables API key auth):

```bash
VORTEXMQ_MODE=dev ./gradlew run
```

Run the full test suite and build the Fat JAR:

```bash
./gradlew check buildFatJar
```

Preview documentation locally:

```bash
uvx zensical serve
```

## Pull Request Guidelines

1. Fork the repository and create a topic branch from `main` (e.g. `feat/postgres-backend`, `fix/ssrf-ipv6`).
2. Write unit and/or integration tests covering your changes.
3. Ensure `./gradlew check` passes cleanly without warnings or regressions.
4. Keep commits focused and descriptive (Conventional Commits style preferred: `feat:`, `fix:`, `docs:`, `chore:`).
5. Include `// SPDX-License-Identifier: Apache-2.0` at the top of new Kotlin source files.
6. All contributions are licensed under the Apache License 2.0.

## Code of Conduct

Participation in this project is governed by our [Code of Conduct](CODE_OF_CONDUCT.md).
