# Contributing to MARZ

Thank you for your interest in contributing to MARZ! This guide will help you get started.

## Development Setup

1. Fork and clone the repository
2. Ensure you have Java 17+ and Maven 3.9+ installed
3. Run `mvn clean install` to build and test
4. Create a feature branch from `main`

## Pull Request Process

1. Create a feature branch: `git checkout -b feature/your-feature`
2. Write your code with tests (see [Checks](#checks) for the coverage minimum)
3. Run `mvn clean verify` to run the tests and all checks
4. Submit a PR against `main` with a clear description
5. Ensure CI passes before requesting review

## Code Standards

- Follow the existing code style
- Public types and methods must have Javadoc
- New features require unit tests
- Integration tests for cross-component behavior

## Checks

`mvn clean verify` runs all of these, and CI runs the same checks on Java 17 and 21. Each check fails the build.

| Check | Rule | Run it alone |
| --- | --- | --- |
| Coverage | At least 80% line and 80% branch coverage, each for the whole starter | `mvn clean verify` (report: `target/site/jacoco/index.html`) |
| Style | Checkstyle, with the rules in `config/checkstyle/checkstyle.xml` | `mvn validate` |
| Dependencies | No duplicate declarations, and one version for the Jackson modules | `mvn validate` |

If you change a dependency or a plugin, set its version in the `properties` of `pom.xml`.

## Reporting Issues

- Use the GitHub issue templates (bug report or feature request)
- Include reproduction steps for bugs
- Include your Java version, Spring Boot version, and OS

## License

By contributing, you agree that your contributions will be licensed under the Apache License 2.0.
