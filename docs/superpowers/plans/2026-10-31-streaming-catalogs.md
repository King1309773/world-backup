# Strict Streaming Catalog Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Remove full-text and full-JSON-tree intermediate catalog allocations while preserving format, strict validation, cancellation and error precedence.

**Architecture:** A bounded lexical-checking Reader feeds a strict token reader which builds typed catalog models and strictly discards unknown values. Known-field semantic errors are retained until the document is syntactically complete and its format version has been checked, preserving the old parser's error ordering. The writer and atomic publication code stay unchanged; a test-only baseline snapshot enables differential correctness and isolated-JVM heap comparisons.

**Tech Stack:** Java 8, existing Gson 2.8.0 JsonReader, JUnit 4, cached Forge build; no new dependency or format version.

---

## Context and execution

Package C of approved `docs/superpowers/specs/2026-10-31-restore-io-catalog-performance-design.md`. Independent of restore algorithms and background throttling; execution follows package A and the package B decision/work. Use current branch `feat/restore-io-catalog-performance` in `E:\PCL\.minecraft\versions\RLCMJ V4.0 BETA3\world-backup-mod`, in place as requested. Never read user worlds, install/push/tag/merge, or stage the unrelated release JAR.

Use the exact Java 8/cache/offline Gradle arguments in `2026-10-31-restore-measurement.md`, variable `$restoreGradleArgs`. Serialize Gradle and performance runs. Baseline parser source is `0790097:src/main/java/com/rlcmj/worldbackup/storage/CatalogStore.java`; capture it before modifying CatalogStore with apply_patch and document the only mechanical class/constructor renames.

## File map

- New `storage/StrictCatalogReader.java`: schema-specific streaming parser, exact types, field tracking, deferred semantic diagnostics, typed model building.
- New `storage/StrictJsonInput.java`: decoded-character limit and incremental original lexical checks spanning buffers, cancellation and EOF handling, then strict token helper/unknown-value traversal if needed. Keep units focused; no whole input string/tree.
- Modify `storage/CatalogStore.java`: replace load parser only, preserve public overloads, constructor injection/ParseObserver compatibility for existing tests, writer/atomic logic and final semantic validation.
- New test-only `storage/LegacyCatalogStore.java`: mechanically renamed old baseline, no production references. New `StrictCatalogReaderTest.java`; extend `CatalogStoreTest.java` for real load integration and error-ordering regressions.
- New `tools/performance/CatalogReadComparison.java`, `run-catalog-read.ps1`: generated files, both readers, correctness fingerprints, isolated JVM heap/time evidence.
- Root owns report `docs/performance/2026-10-31-streaming-catalog-results.md` and verification continuation. No model mutability, GUI/layout, archive or config changes in this package.

## Task C1: Strict bounded streaming reader and load integration

- [x] **1. Preserve baseline and write differential tests before changing load.** Assert equivalent BackupCatalog values or equivalent translated BackupException categories for current tests plus generated schema/unknown-value permutations. The baseline is test-only and compiled into tools, never the JAR.

```java
BackupCatalog before = new LegacyCatalogStore().load(repository, cancellation);
BackupCatalog after = new CatalogStore().load(repository, cancellation);
assertEquals(before, after);
```

For invalid input, call each independently with fresh cancellation, capture `BackupException.getTranslationKey()` and important arguments (unsupported format value), and assert equality. Include invalid known structure before/after an unsupported integer version: valid JSON must report unsupported version before known-field type errors; malformed JSON anywhere still corrupt. Size/cancellation/read failure retains prior categories.

The legacy loader reads the bounded source before checking syntax. Include malformed prefixes followed by oversized suffixes and source-read failures in characterization: an early streaming syntax diagnosis must not hide the existing size/read/cancellation category. A bounded drain on a retained syntax failure is acceptable to preserve this ordering; cancellation still stops immediately, and no input text/tree is retained merely to defer diagnostics.
- [x] **2. Add new RED coverage for streaming, not invented functional regressions.** Inject a custom bounded/chunked Reader into the production-used StrictCatalogReader seam, cancel after a known token count while a large suffix is still unread, and assert the suffix was not fully consumed/materialized. Differential/golden tests that already pass are characterization, not RED. New cross-buffer lexical tests fail until the lexical checker exists.

```java
// Reader's next chunk crosses between backslash and 'u', then its four hex digits.
// Same semantics at chunk sizes 1, 2, 7, 4096; use actual parser seam.
for (int chunk : new int[] {1, 2, 7, 4096}) {
    assertEquals(expected, parseChunked(validUnicodeCatalog, chunk));
    assertCorrupt(parseChunkedInvalidEscape, chunk);
}
```

- [x] **3. Implement StrictJsonInput.** Count exactly the decoded characters returned from underlying UTF-8 Reader, including unknown fields and trailing whitespace; allow exactly the existing `64*1024*1024` limit, reject the next character. Mirror existing raw-string validation state across buffers (inside string, escaped, remaining Unicode hex), reject raw controls/invalid escapes, let valid escapes and non-ASCII pass. Preserve cancellation checks every bounded read and token work; close reader normally. Retain current depth counting 128 root convention. Do not switch to byte limits or use `readAll`/StringBuilder for entire input.

Character counting means Java Reader UTF-16 char units, exactly like the old StringBuilder.length; a supplementary Unicode character occupies two units. Include actual emoji and escaped surrogate text in differential limit/buffer tests so this is not accidentally changed to UTF-8 bytes or Unicode code points.
- [x] **4. Implement StrictCatalogReader schema parsing.** Use JsonReader with lenient=false and inspect peek types before nextString/nextLong; preserve integer text regex `-?(0|[1-9][0-9]*)`, range via Long.parseLong/BigInteger for version, negative mtime allowed. Track decoded object keys including unknown objects and reject duplicates. Strictly traverse unknown arrays/objects/primitive tokens with depth/cancellation checks, never Gson skipValue alone. Known model construction preserves defensive copies, raw normalized-path equality checks and semantic constraints. Do not normalize away an invalid original key before validating it.

```java
if (reader.peek() != JsonToken.STRING) {
    // Retain a known-field semantic error and strictly consume this value;
    // do not let nextString coerce a number or override format-version precedence.
}
```

All syntax must be consumed through END_DOCUMENT before returning or throwing a retained semantic error. Syntactic faults are immediately corrupt; after valid syntax check required numeric format version, then retained structure errors, then existing semantic validation. Do not return any partial catalog. Every known/unknown object's duplicate keys, arrays and nested values retain structural limits even once an error has already been retained.
- [x] **5. Wire CatalogStore.load without touching save.** Keep outward IO/corrupt/too-large/version/cancel distinctions and existing ParseObserver tests working through actual token processing. No full JsonElement document in new load path. Keep writer Gson serialization and AtomicWriter signatures/recovery implementation unchanged; remove only obsolete load parser helpers/imports after all tests green.
- [x] **6. Run GREEN/integration:** filtered `test --tests '*CatalogStoreTest' --tests '*StrictCatalogReaderTest' --tests '*BackupManagerListLoaderTest' --tests '*BackupRepositoryTest' --tests '*SnapshotPlanTest' --tests '*BackupRestorerTest'`, then full `test`. Inspect XML, source diff and whitespace; commit exact files as `perf: parse strict catalogs without full JSON intermediates`. Spec review then quality review, fix important issues before C2.

## Task C2: Differential correctness and isolated-JVM heap/time evidence

- [x] **1. Build tool using the runner/classpath pattern from run-backup-list.ps1.** Compile the test-only baseline and new harness with existing main classes/Gson/Log4j, no Gradle inside runner. Parent creates only owned `catalog-read-*` fixtures below build/performance. Child readers must only receive the exact generated index, never enumerate worlds; each child prints mode, input chars/UTF-8 bytes/files/versions, model correctness fingerprint, elapsed, GC count/time, and Java-heap evidence.
- [x] **2. Generate comparable cases:** realistic small known catalogs, many-file/repeated-manifest catalogs, near-character-limit catalogs, large strictly valid unknown arrays/objects, and malicious unknown duplicate/invalid-escape/depth-limit cases. Multibyte names prove decoded-character versus UTF-8-byte limits are unchanged. Include a large known model so unknown-field-only savings are not overgeneralized.
- [x] **3. Measure with independent JVMs and bounded heaps.** Use MemoryPoolMXBean heap peak measurements, clearly label sum of pool peaks as a conservative non-simultaneous upper bound if used. Also run controlled fixed-Xmx success/failure probes with identical generated input and correctness checks. Never call a single Runtime usedHeap sample a peak; do not equate process working set to Java heap. Count GC and report its influence.
- [x] **4. One warmup and three samples/mode/case, alternate order.** Validate same model fingerprint/errors every time. Report median/min/max for elapsed; report heap/GC and Xmx thresholds separately, without fabricated statistical confidence or FPS/UI claims. Keep raw output outside build using apply_patch before any clean build. Abort on correctness/child exit mismatch.
- [x] **5. Prove child termination before exact owned cleanup.** No broad folder deletion or killing unrelated Java. Wait for started children; failure to prove exit retains fixture and prints path. Commit exact tools as `perf: compare streaming catalog heap and parsing costs`, root archives evidence/report. Independent spec then quality reviews.

## Task C3: Combined local verification handoff

- Integration target is local test version **1.4.0**: after B/C reviews, update only `build.gradle` and `WorldBackup.VERSION` together, then verify processed `mcmod.info` and the resulting JAR agree. This number is an integration target, not evidence that a new artifact has been built. Keep the current branch and checkout as-is under the already confirmed local-only workflow; no merge, install, tag, push or release.
- [x] Check all A/B/C acceptance evidence and review statuses; no restore-selective-extraction rewrite hidden in this package.
- [x] Root runs full fresh clean Java 8 test/build, reports actual skips, and audits a matching local runtime/build version, ZIP integrity, classes major52, language parity/duplicates, AT, absence of baseline/tests/tools/secrets; calculate JAR SHA/size.
- [x] Update README/CHANGELOG/verification with actual behavior and limitations including limiter default0, unthrottled critical stages, timeout interaction and character limit semantics. Keep branch/local artifact uninstalled and unpublished.

## Plan self-review

Schema/lexical controls, exact limits, format-priority diagnostics, actual cancellation, unknown traversal, unchanged save, immutable models, real differential comparison and heap evidence map to C1/C2. Final integration/audit maps C3. Public methods and baseline types are defined consistently; tests have actual stimuli, runner/policy requirements are explicit. No unbounded input/cache, unsafe parse bypass or cross-session recovery authorization is introduced.
