# Contributing

Contributions that sharpen failure-mode analysis, fix subtle edge cases, or improve the Java 21 reference implementations are welcome.

## Standards

1. **Production precision:** Focus on real failure modes, concrete trade-offs, and clear invariants. Avoid fluff or generic marketing language.
2. **Zero external dependencies:** All Java 21 code under `code/` must compile with `javac --release 21 -Xlint:all -Werror` and pass `./run-tests.sh` without Maven, Gradle, or external libraries.
3. **Deterministic tests:** Inject `java.time.Clock` for time-dependent logic so tests never flake or sleep unnecessarily.
4. **Clean prose:** Use standard commas, colons, periods, or parentheses instead of em-dashes or en-dashes. Verify all relative Markdown links before opening a PR.

## Local Verification

```bash
./run-tests.sh
```
