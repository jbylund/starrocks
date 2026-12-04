# fe-pg WS3: parser spike

- Status: complete
- Date: 2026-12-03
- Parent: [WS3: PG dialect](ws3-pg-dialect.md)

This records the parser comparison that [WS3](ws3-pg-dialect.md#parser-choice) called for, and the decision it produced. The spike code is throwaway and lives outside the tree, in `/Users/joseph.bylund/scratch/fe-pg-tools/ws3-spike/` (corpus, JNI wrapper, ANTLR build, benchmark harness, raw results). Nothing from it is merged.

## Decision

**Use libpg_query (tag `18.1.0`) through a small JNI wrapper.** It is exact where it matters (grammar fidelity and PG-identical error messages and positions), it was as fast as the best ANTLR configuration, and its packaging cost is bounded and known. The ANTLR PG grammar parsed the whole corpus too, but it rejects valid PG that the corpus did not contain, it needs an ANTLR runtime newer than the one FE ships, and its error output would need a translation layer. Calcite Babel is out on coverage alone.

The integer-division rewrite uses a post-analysis pass, as described under [Integer division](#integer-division).

## Method

- **Environment.** `sr-dev` container, JDK 21, aarch64, 6 CPUs. JVM options: `-Xmx3g`, no tuning. One thread.
- **libpg_query.** Tag `18.1.0` (PG 18 grammar, a superset of PG 14 syntax). Built with `make build`, wrapped by a 90-line JNI file (`pgq_jni.c`) that exposes `parseProtobuf`, `parseJson` and `split`, and turns a PG error into a Java exception carrying the message and the cursor position. Output decoded with protobuf-java 3.25.9 classes generated from libpg_query's `pg_query.proto`, and, for the JSON path, with Jackson.
- **ANTLR.** `antlr/grammars-v4` `sql/postgresql` (`PostgreSQLLexer.g4` 24.6 KB and `PostgreSQLParser.g4` 111 KB) at the current head, with its Java base classes. Generated and run with ANTLR 4.13.2 (see [packaging](#packaging-cost) for why not 4.9.3). Three modes: `LL` (default full-context prediction), `SLL` only, and the standard two-stage mode (SLL with `BailErrorStrategy`, then retry with LL on failure).
- **Calcite Babel.** `calcite-babel` 1.40.0, `SqlConformanceEnum.BABEL`, double-quote quoting, lower-case folding. Coverage only.
- **Coverage.** A statement counts as parsed when the parser reports no error. Parse trees were not compared for equality, except in the targeted [fidelity](#grammar-fidelity) checks.
- **Speed.** 30 warm-up rounds over the whole corpus, then 20 timed rounds, one `System.nanoTime` sample per statement and round (10,660 samples). The numbers are median and p99 across all samples. Because repeated rounds also warm ANTLR's DFA cache with the exact test queries, which flatters ANTLR, a second run clears the DFA and trains it on the other categories only (the "held-out" rows).

## Corpus

Built in `ws3-spike/corpus/` (our own, 233 statements) and `ws3-spike/corpus_ws4/` (a read-only snapshot of WS4's recorded client corpus, 300 statements; psql 110, psycopg2 24, psycopg3 30, SQLAlchemy 136).

| Category | Statements | Source |
| --- | ---: | --- |
| psql | 27 | `psql -E` against `postgres:14` for `\dt \d t \d+ t \dn \l \dv \df \du \di \ds \dT \dx \dp \dE \dg \dm \dO \dF \dC \z`, deduplicated |
| jdbc | 38 | pgJDBC `DatabaseMetaData` queries (getTables, getColumns, getPrimaryKeys, getImportedKeys, getIndexInfo, type lookup) and SQLAlchemy dialect reflection queries, written from their source |
| tpch | 22 | TPC-H Q1-Q22 in PG syntax |
| pgspecific | 146 | `::` casts, `ILIKE`, `~` family, dollar quoting, `E''`, `IS DISTINCT FROM`, `FILTER`, `generate_series`, `= ANY`, windows, CTEs, `LIMIT ALL`, `ON CONFLICT`, `RETURNING`, DDL with PG types, transaction control, `COPY`, `PREPARE`, and more; plus one PG 15 `MERGE` |
| ws4 | 300 | WS4 recording of psql, psycopg2, psycopg3, SQLAlchemy |
| **Total** | **533** | |

Each of our own statements was also run against a real `postgres:14` (container `fepg-ws3-pg`, port 56301) as a syntax oracle. All pass except `MERGE` (PG 15) and one `5 !` postfix factorial (removed in PG 14), which were fixed or isolated.

Two extra sets: **tricky** (64 expression forms about precedence and rare syntax) and **invalid** (25 malformed statements, with the real PG 14 messages kept in `invalid/pg14_messages.txt`).

## Results

### Coverage

| Category | n | libpg_query | ANTLR LL | ANTLR two-stage | ANTLR SLL only | Calcite Babel |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| psql | 27 | 27 | 27 | 27 | 24 | 25 |
| jdbc | 38 | 38 | 38 | 38 | 33 | 35 |
| tpch | 22 | 22 | 22 | 22 | 22 | 13 |
| pgspecific | 146 | 146 | 146 | 146 | 143 | 62 |
| ws4 | 300 | 300 | 300 | 300 | 199 | 236 |
| **Total** | **533** | **533 (100%)** | **533 (100%)** | **533 (100%)** | **421 (79%)** | **371 (70%)** |

- libpg_query has no failures. ANTLR with LL or two-stage also has none. SLL alone is unsound: it fails 112 valid statements, mostly `= ANY(...)` forms, so a single SLL stage cannot be used without the LL fallback.
- Calcite Babel fails on dollar quoting, `E''`, `ON CONFLICT`, `RETURNING`, PG DDL types, array subscripts, `LIMIT $1`, `interval '1 day'` forms and more. Its failure list is in `results_calcite.txt`. It is not a candidate.

### Grammar fidelity

The corpus has 100% coverage for both main options, so it cannot separate them. The **tricky** set can: 64 expression forms, of which PG 18 accepts 63 (it rejects `a IS DISTINCT FROM b IS TRUE`, correctly).

| | libpg_query | ANTLR |
| --- | ---: | ---: |
| Valid forms accepted | 63 / 63 | 55 / 63 |

The ANTLR grammar rejects these valid PG forms: `a IN (1,2) = true`, `a NOT IN (1,2) = false`, `a IS NULL = true`, `- - a`, `a ^ b ^ c`, `2 ^ 3 ^ 2`, `a IS JSON`, `a IS NOT JSON OBJECT`. These are rare in client traffic, but each is a case where the user gets an error from fe-pg that PG would not give, and each needs a grammar patch we would then own. It also accepts some input PG rejects, because a grammar does no semantic checks (`FETCH FIRST 3 ROWS WITH TIES` without `ORDER BY` is accepted; libpg_query rejects it, as PG does).

ANTLR also folds each precedence level into one flat rule (`a_expr_add` holds `a - b - c` as one node), so the AST builder must rebuild associativity itself.

### Parse speed

Warm, all 533 statements, 20 rounds. Microseconds per statement.

| Option | median | p90 | p99 | max |
| --- | ---: | ---: | ---: | ---: |
| libpg_query, native only (protobuf bytes) | 18 | 74 | 151 | 722 |
| **libpg_query, protobuf bytes decoded to Java objects** | **34** | 136 | **307** | 2,000 |
| libpg_query, JSON string only | 9 | 33 | 75 | 202 |
| libpg_query, JSON string and Jackson tree | 18 | 74 | 184 | 1,398 |
| ANTLR LL | 149 | 706 | 1,800 | 5,186 |
| ANTLR SLL only (unsound, for reference) | 21 | 74 | 170 | 2,024 |
| **ANTLR two-stage** | **21** | 299 | **829** | 2,014 |

Held-out run (ANTLR DFA cache cleared, trained on the other categories, then the first sight of a category): two-stage median 49 to 396 us and p99 4.7 to 9.7 ms on the first pass, falling to 9 to 47 us (p99 0.15 to 1.3 ms) after 20 repetitions. LL stays at 119 to 366 us median for the heavier categories even after repetition.

Cold start: the first parse in a fresh JVM costs 462 ms for ANTLR (class load and ATN deserialization of a 721-rule grammar) and 90 ms for libpg_query (including `System.load`). Later parses are fast.

Large and adversarial queries, median of five runs after one warm-up run, in ms:

| Query | libpg_query (decode) | ANTLR two-stage | ANTLR LL |
| --- | ---: | ---: | ---: |
| 1000-column select | 1.7 | 1.0 | 1.1 |
| 200-way UNION ALL | 1.4 | 1.0 | 7.1 |
| 5000-item IN list | 3.3 | 4.5 | 4.9 |
| 2000-term OR chain | 6.0 | 2.9 | 70 |
| 1000-branch CASE | 4.3 | 2.6 | 32 |
| 100-table join chain | 0.6 | 0.3 | 3.7 |
| 5000-row INSERT VALUES (114 KB) | 14.8 | 14.6 | 18.1 |
| 1 MB string literal | 1.6 | 2.7 | 2.7 |

Reading: parse speed does not decide this. Both options are well under a millisecond for client and BI queries, which is small next to planning. What the numbers do show: the "ANTLR is slow" worry is real only for LL mode (4 to 25 times slower, 70 ms for a 2,000-term OR chain), and the two-stage mode fixes most of it, but its p99 stays 3 to 4 times libpg_query's because queries that need the LL fallback pay the full price.

### Depth and crash behavior

| Input | libpg_query | ANTLR |
| --- | --- | --- |
| 600 nested parentheses, default thread stack | ok | ok |
| 1,000 nested parentheses | ok | `StackOverflowError` |
| 20,000 nested parentheses | clean error `memory exhausted` | `OutOfMemoryError` (3 GB heap) |
| Chains of 4,000 `+`, `UNION ALL` or `JOIN` | ok | ok (flat) |
| Chains of 8,000 | clean error (`stack depth limit exceeded`, or `nested too deeply to serialize`) | not tested |
| 400,000-term OR chain (21 MB of output) | ok, 1 s | not tested |

libpg_query never crashed the JVM in any test: not on the 100,000-deep input, not on long chains, not on a Java thread with the default stack. PG's own depth checks fire first and surface as ordinary errors. The risk that remains is a bug in C code, which JNI cannot contain (see [risks](#risks-and-mitigation)).

One pitfall found on the Java side: protobuf-java stops decoding at nesting depth 100 by default. A 200-way `UNION ALL`, a 100-table join chain and 50 nested subqueries all fail with `InvalidProtocolBufferException: Protocol message had too many levels of nesting` unless the code calls `CodedInputStream.setRecursionLimit(...)`.

### Error positions and messages

On all 25 malformed statements both options reject. Compared with real PG 14:

| | libpg_query | ANTLR |
| --- | --- | --- |
| Message text | Identical to PG (`syntax error at or near "FORM"`, `syntax error at end of input`, `unterminated quoted string at or near ...`) | ANTLR's own: `mismatched input 'FORM' expecting {...}`, `no viable alternative at input ...`, often with an expecting-set of hundreds of tokens |
| Position | `cursorpos`, 1-based, same as PG's `LINE 1: ... ^` caret | line and 0-based column; for end-of-input errors it points at the previous token, not the end |
| Unterminated quote or dollar quote | PG's message | `no viable alternative at input` or a wrong column |
| SQLSTATE | none returned; map all to `42601` | none; map all to `42601` |

psql and pgJDBC show the message and caret to the user, so this is visible. ANTLR would need a custom error strategy and message formatter to get close, and it would still differ on the tail of cases.

### Packaging cost

| | libpg_query (JNI) | ANTLR PG grammar |
| --- | --- | --- |
| New artifacts | one native library per platform, about 2 MB each stripped (`linux-x86_64` 2.08 MB, `linux-aarch64` 2.10 MB, `macos-aarch64` 1.80 MB); generated protobuf Java | two generated classes: `PostgreSQLParser` (2.8 MB source, 0.96 MB class) and `PostgreSQLLexer`, plus listener classes: 734 classes, 3.1 MB, 1.1 MB in a jar |
| Generated Java | 16 MB single source file, 12 MB of classes, 3.8 MB jar; the `lite` flavor is 8.7 MB source, 7.4 MB classes, 1.9 MB jar | included above |
| Runtime dependency | `protobuf-java`, already in FE (`3.25.9` in `fe/pom.xml`). No new Maven dependency | `antlr4-runtime` **4.10 or newer**. FE ships **4.9.3** |
| Build | Native: `make build` (7 s on a Mac, 12 s in the container) plus one `gcc` line for the JNI file. Reproducible in Docker for each platform | Maven `antlr4-maven-plugin`; 25 s |
| Licenses | libpg_query BSD-3-Clause (vendored PG source is the PostgreSQL license; upb and xxhash are BSD) | grammar MIT; ANTLR runtime BSD-3-Clause |
| PG version upgrades | New libpg_query tag each PG major (about May) and patch releases; a major upgrade changes the protobuf node schema (PG 15 changed `String` and constant nodes), so the AST builder needs a review | Community grammar; PG syntax additions land when someone patches it. Lags are visible in the gaps above |

Details that matter for shipping libpg_query:

- **JNI, not JNA.** A custom wrapper turns errors into exceptions and copies bytes once. JNA is already in the FE `lib/` (5.12.1) and could call `pg_query_parse_protobuf` without C, but it needs by-value struct returns and still needs libpg_query built as a shared library on every platform, so it saves nothing on the build side. JNI it is. FFM is not an option on JDK 17.
- **glibc floor.** The first aarch64 build, on Ubuntu 24.04, requires `GLIBC_2.38` and so fails to load on RHEL 8, CentOS 7, Ubuntu 20.04 and 22.04. Building in `quay.io/pypa/manylinux2014` (GCC 10, glibc 2.17) gives a library that needs only `GLIBC_2.17`, and it parses the whole corpus. Release builds of the natives must use that image (or StarRocks' own CentOS 7 dev-env image), not the dev-env Ubuntu image. musl (Alpine) is not covered.
- **x86_64.** Built under `--platform linux/amd64` emulation in about two minutes; the output was not run (no x86 host). The pipeline and image are the same as aarch64, so the risk is low, but CI must run the parse test on a real x86_64 host before release.
- **macOS.** Built on the host with Apple clang (7 s). It needs a `jni_md.h` for Darwin, which the Linux JDK does not carry; a 10-line hand-written header was used. It was not load-tested for lack of a host JDK.
- **Proto Java generation.** Even with `protoc 25.9` the generated `Token` enum does not compile: its constants `VALUES` and `JSON_VALUE` collide with generated members. The scan-token enum is not needed, so remove or rename those two constants before generating (the spike renamed them with `sed`). Generating with the older protoc 3.16 from the dev image prints "vulnerable protobuf generated type" warnings at runtime; use the `protoc` that `fe-core` pins (`com.google.protobuf:protoc:${protobuf-java.version}`).
- **Compile memory.** The 16 MB source needs about 2 to 4 GB of javac heap.
- **ANTLR version conflict.** The grammar uses lexer-rule options and `caseInsensitive` (ANTLR 4.10 and later). ANTLR 4.9.3 (FE's version) cannot read it: 10 errors on the lexer. Generating with 4.13.2 works but the generated parser needs the 4.13 runtime, and runtime 4.10+ rejects serialized ATNs produced by 4.9.3. The choices are to upgrade ANTLR for the whole FE and regenerate StarRocks's own grammars (edits `fe/pom.xml`, which the [diff guard](README.md#core-changes) forbids), to shade-relocate a second ANTLR runtime inside fe-pg, or to rewrite the grammar's case-insensitivity for 4.9.3. Each is real work, and each is on top of a grammar fork.

### Mapping cost

Averaged over the 533 statements (those both parsers accept):

| | libpg_query protobuf | ANTLR parse tree |
| --- | ---: | ---: |
| Nodes per statement | 83 | 370 |
| Median tree depth | 11 | 41 (max 191) |
| Distinct node or rule kinds seen in the corpus | 86 of 271 `Node` kinds | 351 of 721 parser rules |

- **libpg_query.** Each PG construct is one typed message (`SelectStmt`, `A_Expr`, `FuncCall`, `TypeCast`, `ColumnRef`, `JoinExpr`, `SubLink`, `WindowDef`, `CreateStmt`, `ColumnDef`, `InsertStmt`, `OnConflictClause`). Operator expressions are binary `A_Expr` nodes with the operator name as a string and the associativity already resolved. `NodeCase` on the `Node` oneof gives a typed switch. Source offsets are on most nodes (`location`).
- **ANTLR.** The tree mirrors the grammar, so a scalar expression passes through about 20 precedence-layer rules (`a_expr_qual`, `a_expr_lessless`, `a_expr_or`, and so on), and chains are flat lists. Each layer needs its own visitor method, and the visitor must rebuild PG semantics from a grammar that was not written to produce them. This is the same cost the Trino dialect pays in `fe-core` (`com.starrocks.connector.parser.trino`, about 2,700 lines in total, including its `AstBuilder`), but for a larger and less regular grammar.
- **Splitting statements.** libpg_query's `pg_query_split_with_scanner` splits on the real PG lexer, so quoted semicolons, dollar quoting and comments are right by construction. With ANTLR the splitter would reuse the lexer plus token logic.

### Calcite Babel

Run for coverage only, since it was cheap: 371 of 533 (70%), and 62 of 146 on PG-specific constructs. Its dependency set is 29 MB of jars, and it produces a second AST (`SqlNode`) that would need mapping. Not pursued.

## Why libpg_query

| Criterion | libpg_query | ANTLR | Verdict |
| --- | --- | --- | --- |
| Coverage on corpus | 533 / 533 | 533 / 533 (LL, two-stage) | tie |
| Grammar fidelity | exact | 8 of 63 valid forms rejected, accepts some invalid | libpg_query |
| Speed (warm median, p99) | 34 us, 307 us | 21 us, 829 us (two-stage) | tie in practice |
| Deep input | clean errors | `StackOverflowError` near 1,000 nesting | libpg_query |
| Error text and position | PG-identical | custom layer needed, still differs | libpg_query |
| Packaging | 3 native libs, glibc 2.17 build image, JNI file | runtime version conflict with FE's ANTLR 4.9.3 | libpg_query for the FE; ANTLR is pure Java |
| Crash isolation | C code in the JVM process | none needed | ANTLR |
| Mapping effort | smaller, typed tree | larger, flat precedence layers | libpg_query |
| Maintenance | track a PG major each year | own and patch a grammar fork | libpg_query |

The two costs libpg_query adds are native packaging and the in-process C risk. Both are bounded and mitigated below. The two costs ANTLR adds, a runtime conflict in a codebase that bans edits to upstream files, and an error experience that differs from PG's, have no clean mitigation.

## Consequences

**Dependencies added to fe-pg.** No new Maven dependency. `protobuf-java` is already managed in `fe/pom.xml`. fe-pg adds:

- `fe/fe-pg/src/main/proto/pg_query.proto`: libpg_query `18.1.0`'s file with `VALUES` and `JSON_VALUE` renamed in the scan-token enum. Generated by the same `protobuf-maven-plugin` configuration that `fe-core` uses, with `protoc` pinned to the `protobuf-java` version. The `lite` generator halves the size and still compiles against the FE's full `protobuf-java`; use it if jar size matters.
- `fe/fe-pg/native/`: `pgquery_jni.c`, a pinned `libpg_query` tag and checksum in a build script, and a script that builds all three platforms in the manylinux image.
- `fe/fe-pg/src/main/resources/native/<os>-<arch>/`: the three prebuilt libraries (about 6 MB in git per update, which happens about once a year).
- `com.starrocks.pg.sql.parse.PgQueryNative`: extracts the right library to a temp directory and calls `System.load`.

**How it ships.** The libraries sit in the fe-pg jar. `fe-server` already depends on fe-pg (D1), so every FE carries them in `lib/` with no `build.sh` change. Loading happens on first use of the postgres dialect, not at FE startup.

**Risks and mitigation.**

| Risk | Mitigation |
| --- | --- |
| A native crash kills the FE | Tested on 100,000-deep and 400,000-term inputs: no crash. Cap statement size (a session variable, default 16 MB) before calling native code. Run parse on threads with a known stack size. The fuzzing campaign in WS5 is `deferred`; until then, keep the input path narrow (UTF-8 bytes in, bytes out, no callbacks). If a crash class appears, the fallback is a worker process behind a pipe, not ANTLR |
| Library does not load (old glibc, musl, unsupported arch) | Build natives in the manylinux2014 image; load failure turns into a `58000` error on use of the postgres dialect, and the FE still starts and serves MySQL. A startup self-test logs the platform and the parse of `select 1` |
| x86_64 and macOS builds not executed in the spike | WS5 CI runs the unit tests on a real x86_64 Linux host before the first release |
| PG major upgrade changes the node schema | Pin one tag. The AST builder switches on node kind, so a version bump fails at compile time where nodes were renamed. Golden tests (WS3) and the corpus catch the rest |
| Generated protobuf code is 12 MB of classes | Use the `lite` generator (7.4 MB). A hand-written JSON path through Jackson is the fallback (18 us median) but loses typing |
| Error `cursorpos` counts characters (checked with multi-byte text), while node `location` offsets are byte offsets in PG's own convention | Convert at the boundary and test both with multi-byte text |

## Integer division

Decision: **a post-analysis rewrite through `CompatAnalyzer`, not a type pass in fe-pg.** More exactly, a two-pass build driven by the stock analyzer as the type oracle.

PG's `int / int` truncates. StarRocks's `/` on fixed-point operands returns `DOUBLE` (`ExpressionAnalyzer.getArithmeticFunction`, `DIVIDE` case), and its `DIV` keeps the integer type. So the rewrite is to emit `DIV` when both operands are integer-typed, and only then.

**Why not a type pass at build time.** The pass needs the type of every operand. In real BI queries the operands are columns, aggregates and subquery outputs: `sum(x) / count(*)`, `a.qty / b.qty`, `(SELECT max(n) FROM t) / 2`. Knowing those types in fe-pg means resolving names through joins, derived tables, CTEs, `USING` and lateral references, and knowing every function's return type (`sum(int)` is `bigint` in both PG and StarRocks, so `sum(x) / count(*)` is integer division). That is a second analyzer, and any difference from the real one gives a silent wrong answer, not an error. It also forces catalog access during parsing, which the leader-side parse (no session state) has to avoid.

**How the post-analysis approach works.** `PgDialectParser.parse` builds the AST from the cached PG tree with every `/` as `DIVIDE`, and the statement carries a flag "has division" so the common case pays nothing. When the flag is set:

1. Run the stock analyzer on that AST through `CompatAnalyzer`, with errors ignored (the real analysis reports them).
2. Walk the analyzed tree and collect the source `location` of every `DIVIDE` whose two operand types are both fixed-point integer types.
3. Build the AST again from the cached PG tree, with `INT_DIVIDE` at those locations.
4. Repeat from step 1 until no new locations are found, at most four times. Nested divisions need extra rounds because the types of enclosing expressions depend on the child, and `(a / b) / c` only shows up as integer on the second round. If the limit is reached, keep the last result and add a warning.

The result is a plain StarRocks AST with `DIV`, so stored view definitions regenerated by `AstToSQLBuilder` carry the right operator and the view round trip passes.

**Cost.** One extra analysis only for statements that contain `/`, and an extra build from a cached tree, which is microseconds. Describe already needs `CompatAnalyzer` (WS2), so no new facade method is needed.

**Alternatives rejected.** A subclass of `ArithmeticExpr` that picks its operator from child types fails because the copy constructor (`ArithmeticExpr.clone`) returns a plain `ArithmeticExpr` with the operator fixed. A core hook in `ExpressionAnalyzer` is an upstream edit. A SQL-level expression that behaves like integer division for any type does not exist.

**Not covered.** `numeric / numeric` stays `DECIMAL`, as in PG. Division by zero returns `NULL` in StarRocks and an error in PG; unchanged and documented. Parameters typed `unknown` at Describe are left as `/`.

## Implementation notes for the next WS3 task

- Pin `libpg_query` tag `18.1.0`; the spike's `pgq_jni.c` is the starting point. Add `split` from `pg_query_split_with_scanner` for the splitter and consider `pg_query_scan` for `LOCAL` classification.
- Decode with `CodedInputStream.setRecursionLimit(...)` raised well above 100 (the spike used 100,000).
- libpg_query returns no SQLSTATE; map every parse error to `42601`. `cursorpos` is a 1-based character offset in the query string.
- `ParseResult.stmts[i].stmt_location` and `stmt_len` give each statement's slice for the splitter.
- libpg_query parses PG 18 syntax, so it accepts statements a PG 14 server would reject (for example `MERGE`). `PgDialectParser` rejects unsupported statements by node kind with `0A000`.
- Keep the spike's `Corpus`, its `-- ;;` separator format and the oracle script as the basis for the golden-file suite.
