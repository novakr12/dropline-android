# Contributing to Dropline Android

Thanks for wanting to help improve Dropline Android!

## Before opening a PR

- For bug fixes or small improvements, feel free to open a PR directly.
- For larger features or architectural changes, open an issue first so we can agree on the approach before you spend time writing code.
- Keep pull requests focused on one change at a time.

## Local checks

This project is built with **Kotlin (Android)**. Before pushing, run:

```bash
make check
```

Runs unit tests (`testDebugUnitTest`) and Android Lint (`lintDebug`). Use `make android-test` on a connected device for Espresso checks.

## License

By contributing, you agree that your contributions will be licensed under the project's existing license (`AGPL-3.0-or-later`).
