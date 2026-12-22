---
name: overflow-detector
description: Use when the user wants to audit Java source files, Maven/Gradle projects, or JARs for 32-bit signed integer overflow bugs (CWE-190/191), verify whether an overflow guard or security patch can be bypassed, or compare two versions for overflow regressions using OverflowDetector (Interval Analysis + Z3 QF_BV).
---

# OverflowDetector

Review signed Java `int` arithmetic with interval analysis and Z3 bit-vector constraints. The engine identifies operations that may overflow. Use source code, callers and tests to decide whether a real execution can produce the reported values and whether wraparound is intentional.

## When to Use

Use this skill when the user asks to:

- audit a Java file, Maven/Gradle project, or JAR for integer overflow / CWE-190 / CWE-191 bugs
- check whether an overflow check or guard (`x * k < x`, `x + y <= limit`, `w * h <= 0`, etc.) can be bypassed
- verify a security patch or PR diff for overflow completeness (`--diff`)
- compare two JAR versions or git commits for fixed, incomplete, or newly introduced overflow bugs
- generate concrete trigger inputs (witnesses) or JUnit regression tests for Java `int` overflow bugs
- 检查 Java 代码有没有整数溢出
- 审计这个 Java 项目 / JAR 的溢出漏洞
- 验证这个溢出补丁能不能被绕过 / 有没有彻底修好
- 对比两个版本 JAR 的溢出修复情况

Common trigger words and phrases:

- `int overflow`, `integer overflow`, `CWE-190`, `CWE-191`, `wraparound`, `bypassable guard`
- `整数溢出`, `溢出检测`, `溢出审计`, `溢出补丁验证`, `绕过检查`, `NegativeArraySizeException`
- `OverflowDetector`, `overflow-detector`

Do **not** use this skill for:

- non-Java languages (C/C++, Rust, Go, Python, JavaScript, Solidity)
- `long` (64-bit) arithmetic, floating-point overflow, or unrelated bug classes (SQLi, XSS, race conditions, NPE)

## Analysis scope and limitations

- **Checked expressions** include signed 32-bit addition, subtraction, multiplication, division, negation, and left shift. This covers `++`, `--`, and compound assignments through their underlying operations. The default scope follows results into these uses.
  - allocation / sizing sinks (`NewArray`, `NewMultiArray`, `ByteBuffer.allocate*`, `Arrays.copyOf*`, `System.arraycopy`, and transitive intra-target `sinkParams`)
  - bounds-check `If` comparisons (`a + b <= limit`, `a + b > limit`, etc.)
- **Full arithmetic review** uses `--all` when the user requests all `int` operations or calculations outside the default scope. Check each operation at its execution point, including return values, counters, and field updates. Keep the same scope for both sides of a diff and any follow-up scan.
- **Stage 1** uses `BigInteger` intervals to rule out overflow when the entire result range fits in an `int`.
- **Stage 2** uses Z3 bit vectors to check the remaining uses. Negation overflows only at `Integer.MIN_VALUE`, and division only at `Integer.MIN_VALUE / -1`. A zero divisor raises an exception. Remainder, unary plus, right shifts, and bitwise operations can affect later operands but cannot overflow themselves.
- **Tiers**
  - `HIGH` includes negation, division, overflow-capable multiplication and left shift, and addition or subtraction with two variable operands.
  - `ADVISORY` includes addition or subtraction with a constant, such as a counter update.
- **Model assumptions**
  - Object fields are unconstrained at method entry (no interprocedural heap alias/invariant tracking).
  - Virtual dispatch uses closed-world CHA over the target + `--cp` classes (no reflection/dynamic proxy/native modeling).
  - Always pass compile/runtime dependency JARs via `--cp` when analyzing libraries that inherit fields or error helpers from external superclasses (e.g., `jackson-core` for `jackson-dataformat-protobuf`).

## Workflow

Set `<skill-dir>` to the directory containing this `SKILL.md`. Use the wrapper below to load `.runtime/env.sh` for each run. Leave the host's Java and Tai-e installations, environment variables and shell profiles unchanged. Keep scratch files in a temporary directory and remove them after verification.

```bash
"<skill-dir>/scripts/run.sh" ...
```

*(Note: if `.runtime/env.sh` uses `OVERFLOW_DETECTOR_MODE="docker"`, run `scripts/run.sh` from the directory containing the target files and pass relative paths so `/work` mounts them cleanly.)*

### Step 1. Prepare the target

Determine which input type the user provided:

1. **Single `.java` file** (e.g., `Foo.java`):
   - Pass it directly to `scripts/run.sh <path/to/Foo.java> [--cp <deps>]`. The CLI compiles it automatically in a temporary directory using the isolated JDK 17+ `javac` and cleans up afterwards.
2. **Prebuilt `.jar` or `.class` directory**:
   - Pass it directly to `scripts/run.sh <target.jar|classes-dir> [--cp <dep1.jar:dep2.jar>]`.
3. **Maven or Gradle project**:
   - Compile classes first using the project's existing build tool (without altering host global Java):
     - Maven: `mvn -q test-compile` → target classes at `target/classes`; collect `--cp` via `mvn -q dependency:build-classpath -Dmdep.outputFile=/tmp/od-cp.txt`.
     - Gradle: `./gradlew compileJava` → target classes at `build/classes/java/main`; resolve dependency JARs for `--cp` if superclasses live in external libraries.
   - If the project is multi-module, analyze the relevant module(s) individually so `--cp` stays clean and results stay focused.
4. **Patch / PR / Version Diff** (user asks to verify a fix, compare two JARs, or check a commit):
   - Prepare `<old>` and `<new>` (`.java`, `.jar`, or compiled classes directories for before/after) and use `--diff <old> <new> [--cp <deps>]`.

### Step 2. Run the analyzer

Capture the full output. Pass `--src <src-dir>` when sources are available for compiled targets. Single Java files include source snippets automatically. The default mode groups advisory alerts. With `--all`, the engine prints each finding individually.

- Single target scan:
  ```bash
  "<skill-dir>/scripts/run.sh" [--all] <target> [--cp <deps>] [--src <src-dir>]
  ```
- Semantic patch diff:
  ```bash
  "<skill-dir>/scripts/run.sh" [--all] --diff <old> <new> [--cp <deps>]
  ```

Record the candidate count, Stage 1 exclusions, Stage 2 queries and site outcomes (`UNSAT`, `SAT`, `UNKNOWN`), alert tiers and wall time. If the candidate count is zero, report that the scan found no matching operations. For a diff, preserve the complete summary including unresolved categories.

If the target fails to compile or `scripts/run.sh` exits non-zero, stop and report the concrete blocker (e.g., missing `--cp` dependency or incomplete skill installation per `INSTALL.md`).

### Step 3. Review the evidence

1. Check each SAT witness against the method and its callers. Values from mutually exclusive branches can appear together in a model. Start with the inline snippets and inspect the relevant input bounds and class invariants. Read independent files in parallel when useful.
2. Review grouped `ADVISORY` alerts by method and use kind. Apply a shared invariant only when it holds at each site. If the summary hides a needed detail, inspect the individual operations with `--all` and account for the different scope.
3. In either mode, separate intentional wraparound and overflow handled by later checks. Leave intentional behavior unchanged.
4. Confirm a bug only when a feasible execution can produce the unintended behavior. Identify caller-dependent cases, explain false positives with the relevant branch or invariant, and keep unverified cases open.

### Step 4. Review a patch

If the user asked to fix bugs or verify a patch:

1. Apply overflow-safe Java idioms (do **not** use naive wraparound checks like `a * k < a` or `pixels <= 0`, which fail on multi-wrap inputs):
   - Exact arithmetic throwing `ArithmeticException`: `Math.multiplyExact(a, b)`, `Math.addExact(a, b)`.
   - Subtraction-based bounds checks (once non-negativity is established): `if (len > limit - offset)` instead of `if (offset + len > limit)`.
   - 64-bit widening before comparison: `if ((long) width * (long) height > MAX_PIXELS)`.
2. Rebuild both targets and run the comparison in the original scope.
   ```bash
   "<skill-dir>/scripts/run.sh" [--all] --diff <before> <after> [--cp <deps>]
   ```
3. Review both source locations for each `FIXED` result. Confirm the same calculation and use are being compared. Inspect `INCOMPLETE_PATCH`, `INTRODUCED` and relevant unchanged alerts for remaining issues.
4. Review `UNMATCHED` and `REMOVED` manually. Switching to `Math.multiplyExact` or widening an operand to `long` can remove the original operation. Check the replacement, exception behavior and any narrowing conversion. Report the evidence separately from the engine verdict. Keep `UNKNOWN` open.
5. For requested regression tests, use inputs that can occur together on a verified path and check the expected result or exception.

## Required Output Format

For a chat-only request or quick inline PR review, reply directly. Otherwise, save `OverflowAudit - <target-stem>.md` in the project directory or alongside the target file. Group related findings in tables.

1. **Executive Summary**
   - Target, engine metrics (`Methods`, `Candidates`, `Stage 1 Pruned`, `Stage 2 UNSAT/SAT/UNKNOWN`, `Wall Time`), and Confirmed / Conditional / False Positive counts.
2. **Confirmed Bugs** (compact table + brief root-cause note per distinct pattern)
   - Columns: Method, File & Line, Expression / Sink, Z3 Witness (operand or operand pair and wrapped result), Recommended Fix.
3. **Patch Verification Results** (whenever `--diff` or patching was performed)
   - Full `--diff` summary, manual review of unmatched or removed sites, and any unresolved findings.
4. **Conditional & Triaged False Positives** (compact grouped table)
   - Group repetitive patterns in one row with the exact invariant file/line explaining why the witness is unreachable.

In your final chat response, report the saved report path, key verified findings, and any `--diff` verification results concisely.
