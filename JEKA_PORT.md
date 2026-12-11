# Jeka port of brettwooldridge/HikariCP

Upstream: https://github.com/brettwooldridge/HikariCP (commit a4d93f4f85517f90e632b795486d7102e933d7ff) — original tool: Maven
Status: builds with workarounds

The Maven build is kept as is: both builds coexist.

## How to build

```shell
jeka project: pack              # compile, generate the Javassist proxies, package with the OSGi manifest
jeka project: test              # the tests, with JaCoCo coverage (Docker needed for PostgresTest)
jeka project: test pack         # both
```

No JeKa installation is needed: `./jeka` (or `.\jeka.ps1`) installs the version set in `jeka.properties` (0.11.79).
JeKa runs on JDK 21 (`jeka.java.version=21`) and compiles for Java 11, as `pom.xml` does.

## What was ported

| Maven | JeKa |
|---|---|
| dependencies, scopes and exclusions | `jeka.project.deps`, from `jeka maven: migrateDeps` (`provided` → `[compile-only]`) |
| `maven-compiler-plugin` source/target 11, `-Xlint` | `@project.javaVersion=11`, `@project.compilation.compilerOptions=-Xlint -g` |
| `module-info.java` compiled against modular dependencies | `jeka-src/HikariBuild.java`: passes the dependencies as `--module-path` |
| `exec-maven-plugin` running `JavassistProxyFactory` at the `compile` phase | `jeka-src/HikariBuild.java`: post-compile action running it in a forked JVM |
| `maven-bundle-plugin` (OSGi manifest) | `jeka-src/HikariBuild.java`: bndlib `Builder` with the same instructions, merged into the jar manifest |
| `jacoco-maven-plugin` with excludes | `dev.jeka:jacoco-plugin`, `@jacoco.agentOptions` and `@jacoco.classDirExcludes` |
| Surefire, JUnit 4, `reuseForks=false` | JUnit vintage engine; Surefire's class name patterns; `HikariConfigTest` in its own JVM |

Not ported: `maven-javadoc-plugin` and `maven-source-plugin` jars, `docker-maven-plugin` and `maven-failsafe-plugin`
(no integration test is bound to them), signing and Nexus staging (release profile), `maven-enforcer-plugin`.

The produced jar has the same classes as `mvn package` (82 entries, plus Maven's `META-INF/maven/**` in Maven's jar),
the same uncompressed size of the classes, and the same OSGi headers (`Export-Package`, `Import-Package`,
`Bundle-*`, `Automatic-Module-Name`); only the bnd version (7.1.0 vs 6.3.1) and build metadata differ.

Tests: both builds run 197 tests, all green, 2 skipped by an `Assume` (`TomcatConcurrentBagLeakTest`), including the
7 `PostgresTest` tests on a Testcontainers PostgreSQL.

## Gaps found in Jeka

- **No module path for compilation** — Jeka gives javac the dependencies on the class path only, so a
  `module-info.java` requiring a library module (`requires org.slf4j`) doesn't compile. Workaround: a pre-compile
  action adding `--module-path <dependencies>` to the compiler options.
- **Any custom compile action disables the compile up-to-date check** — by design,
  `JkProjectCompilation.isUpToDateCheckApplicable()` is false as soon as `preCompileActions` or `postCompileActions`
  hold anything else than the default actions, and there is no way to declare an action's inputs and outputs. The two
  actions above make every `jeka project: pack` recompile all 49 sources and regenerate the proxies. Impact: the
  no-change build takes as long as the clean one (see Benchmark).
- **No `<optional>` dependencies** — `jeka.project.deps` can't mark a dependency optional, and the generated POM has no
  `<optional>`: published as is, HikariCP would force `javassist` and `micrometer-core` on all its users. Workaround:
  none (not published here).
- **No post-compile code generation step** — generating classes from the compiled classes (here Javassist proxies)
  needs `jeka-src` code. Expected for such a project-specific step, but `exec-maven-plugin` does it declaratively.
- **No OSGi / bnd support** — as for the RxJava port: about 40 lines of `jeka-src` calling bndlib, and bndlib's
  SLF4J "no binder" noise on every pack.
- **Classes compiled without local variable tables by default** — as for the RxJava port: Jeka never passes `-g`.
  Without it the jar was 8% smaller (155 KB vs 169 KB). Workaround: `-g` in `@project.compilation.compilerOptions`.
- **No fork per test class** — Surefire runs here with `reuseForks=false`; Jeka runs all test classes in one JVM.
  `HikariConfigTest` fails when it runs after other tests (it needs the Log4j configuration untouched).
  Workaround: excluded from the main run and run alone in a second forked JVM from a `test.postActions` step.
- **Maven's class name patterns are not the default** — Jeka runs every class it finds, including `RampUpDown`, not meant
  to run. Workaround: `project.test.selection.addIncludeMavenPatterns()` (only in Java code, not in `jeka.properties`).
- **`project: scaffold` in an existing Maven project** — already in KNOWN_BUGS.md: its `AGENTS.md` (claiming there is
  no `pom.xml`) and sample classes were deleted by hand.

What worked out of the box: `jeka maven: migrateDeps` (dependencies, scopes and exclusions), Testcontainers with
Docker, the JUnit 4 suite on the vintage engine, the JaCoCo plugin with Maven's excludes.

## Benchmark

Median of 5 runs after 1 warmup. Apple M4 Pro (14 cores, 48 GB), macOS 26.6.2, Temurin 21.0.10, Maven 3.9.9.
Maven runs offline (`-o`) without the javadoc jar (`-Dmaven.javadoc.skip=true`), so both builds do the same work.

| Scenario | Maven | Jeka |
|---|---|---|
| Clean compile + package (`mvn package -DskipTests` / `jeka project: pack`, after a clean) | 3.11 s | 1.64 s |
| No change (same commands again) | 2.92 s | 1.62 s |
| Test compile + all tests with JaCoCo, run once (`mvn test` / `jeka project: test`) | 5 min 36 s | 5 min 09 s |

- No change: neither tool skips much. Jeka recompiles everything because of the custom compile actions (see gaps);
  Maven reruns the proxy generation and the bundle plugin.
- Tests: the run is dominated by the pool timeouts and sleeps of the tests themselves. Maven forks one JVM per test
  class; Jeka uses two JVMs.

## Notes

- `OSGiBundleTest` runs 0 tests under Maven, and loads the bundle from `target/classes`:
  it is excluded from the Jeka run.
- The Maven javadoc jar is built on every `mvn package` (javadoc plugin bound to `package`).
