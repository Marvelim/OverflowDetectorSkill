# OverflowDetectorSkill project report

PKU Software Analysis · Fall 2026 · [Repository overview](../README.md)

## TL;DR

Java `int` arithmetic can overflow silently. If `offset + length` wraps around to a negative value, the bounds check `offset + length <= buffer.length` can accept an invalid range. OverflowDetectorSkill pairs a static analyzer that flags possible overflows with an LLM that reviews them in context. By default, it checks array and buffer sizes, length arguments to methods such as `Arrays.copyOf`, and bounds checks. The `--all` option extends the analysis to every supported `int` operation in the target bytecode.

## Motivation

Static analysis pinpoints suspicious calculations, but treating every alert as a bug can lead to many false positives. A caller may already limit `offset` and `length` so their sum always fits in an `int`. In a `hashCode()` method, the programmer may deliberately let `31 * hash + value` wrap around. That’s why we built a coding-agent skill. It guides the LLM through the callers and surrounding code to determine whether the overflow can happen and whether the programmer intended it. When asked to fix a confirmed bug, the agent can edit the code and rerun the analyzer to check the patch.

## 1. Overall structure

OverflowDetectorSkill pairs a Java analysis engine with a [coding-agent skill](../SKILL.md). The engine finds potential overflows. The LLM checks whether the reported inputs are possible and whether the code relies on wraparound. When asked to fix a confirmed bug, the agent patches the code and reruns the analyzer with `--diff`. Any new or unresolved findings go back to the LLM for review.

```text
Java source file, compiled classes, or JAR
                 │
                 ▼
        Tai-e IR and class hierarchy
                 │
                 ▼
     Select size and bounds uses or all operations
                 │
                 ▼
       Stage 1 · Compute ranges ────────────► Result fits in an int
                 │ unresolved
                 ▼
       Stage 2 · Check constraints ────────► UNSAT at every checked use
                 │ SAT or UNKNOWN
                 ▼
     Report findings with source context
                 │
                 ▼
  ┌─► LLM reviews callers and invariants
  │              │
  │              ▼
  │        Confirmed bug? ────────► No or unclear · Explain and leave unchanged
  │              │ yes, fix requested
  │              ▼
  │       Agent patches the code
  │              │
  │              ▼
  │     Rerun analyzer with --diff ────► Review matched sites and test the patch
  │              │ new, unresolved, or inconclusive findings
  └──────────────┘
```

For a single source file, the engine first compiles it in a temporary directory. [Tai-e](https://github.com/pascal-lab/Tai-e) translates bytecode into a simpler intermediate representation (IR) and supplies the class hierarchy. We implemented the control-flow graph, method summaries, interval analysis, constraint generation, and comparison of two versions. [Z3](https://github.com/Z3Prover/z3) solves the generated constraints.

## 2. Technical details

### Finding the calculations that matter

By default, the engine checks `int` calculations that feed into the following uses. We call each such use a *sink*.

| Sink | What the engine checks |
| --- | --- |
| Array allocation | The length of each dimension, including both `rows` and `cols` in `new int[rows][cols]` |
| Buffer allocation | The capacity passed to `allocate` on `ByteBuffer`, `CharBuffer`, `IntBuffer`, or `LongBuffer`, or to `ByteBuffer.allocateDirect` |
| `Arrays.copyOf` | The new array length |
| `Arrays.copyOfRange` | The start and end indices |
| `System.arraycopy` | The number of elements to copy |
| Helper methods in the analyzed code | Arguments that eventually reach any of the allocation or copy operations above |
| Bounds checks | Both sides of `<`, `<=`, `>`, and `>=` in conditions, except comparisons the engine recognizes as checks for wraparound |

For example, this code tries to make a copy twice as long as the original array.

```java
int size = buf.length * 2;
return Arrays.copyOf(buf, size);
```

The second argument to `Arrays.copyOf` sets the new array’s length. The engine [traces `size` back](../engine/src/soc/Summaries.java) to `buf.length * 2` and checks whether the multiplication can overflow on any [path that reaches the copy](../engine/src/soc/MethodCFG.java).

### What changes with `--all`?

With `--all`, the engine checks every supported `int` operation, even if its result never reaches a sink.

```java
static byte[] allocate(int n) {
    int size = n * 2;
    if (n < 0 || n > 100) return null;
    return new byte[size];
}
```

- **Default mode** reports no overflow because only values of `n` from 0 to 100 reach `new byte[size]`.
- **`--all`** flags `n * 2` because it runs before the check. For `n = Integer.MAX_VALUE`, the result wraps to `-2`.

### Which operations can overflow?

| Java `int` operation | When does it overflow? |
| --- | --- |
| Addition, subtraction, multiplication (`+`, `-`, `*`) | The exact result falls outside the `int` range. |
| Increment (`++`) or decrement (`--`) | `++` at `Integer.MAX_VALUE` or `--` at `Integer.MIN_VALUE`. |
| Negation (`-x`) | Only when `x` is `Integer.MIN_VALUE`. |
| Division (`/`) | Only for `Integer.MIN_VALUE / -1`. |
| Left shift (`x << n`) | Doubling `x` a total of `n & 31` times takes it outside the `int` range. |
| Remainder (`%`), unary plus, bitwise operations, right shifts | Never. |

Compound assignments follow the same rules as their underlying operations. Division and remainder by zero throw `ArithmeticException`.

### Stage 1 · Compute a range for each value

[Interval analysis](../engine/src/soc/IntervalAnalysis.java) estimates a range for each value, refining it at branches and using widening and narrowing in loops. We compute [range bounds](../engine/src/soc/Interval.java) with `BigInteger` to avoid overflow in the analysis itself. We skip Stage 2 whenever the entire result range fits in an `int`.

### Stage 2 · Check each use under its own conditions

Stage 1 uses a **non-relational abstract domain**. It tracks each variable’s range independently, so it can lose relationships between variables established by branch conditions. Stage 2 uses **SMT** to recover those constraints and rule out false positives.

For each use, [SmtVerifier.java](../engine/src/soc/SmtVerifier.java) uses *edge dominance* to find the branch conditions that every path to that use must satisfy. It traces operands back to their definitions and asks Z3 whether the same values can satisfy those conditions and cause overflow. [Main.java](../engine/src/soc/Main.java) marks a calculation safe only when the analysis rules out overflow at every modeled use.

| Result | Interpretation |
| --- | --- |
| `UNSAT` | No overflow satisfies the encoded constraints for this use. |
| `SAT` | The solver found values that cause overflow under the encoded constraints. |
| `UNKNOWN` | The solver did not settle the question. The finding stays open. |

### Interprocedural Analysis

Consider a call to `allocator.allocate(n * 4)` through the `Allocator` interface. The engine looks beyond the caller to answer three questions.

- **Which version of `allocate` could run?** Class hierarchy analysis (CHA) finds the loaded classes that implement `Allocator` and looks up `allocate` in each one. It can miss implementations absent from the classpath and calls made through reflection.
- **Can execution reach the next line?** If exception analysis finds that every implementation always throws, the engine skips the rest of that path. A `catch` block can still run.
- **Why check `n * 4`?** If an implementation uses its argument as an array length, its method summary tells the engine to check `n * 4` in the caller. Summaries also record which arguments affect a method’s return value and the range of possible `int` results.

### Comparing two versions

After a patch, we run [`--diff <old> <new>`](../engine/src/soc/PatchDiff.java) in the same mode on both versions. Within a method, we group sites by the IR expression (including operands and constants) and the kind of use. In an edited method, a repeated expression in the same group is ambiguous. For a unique pair we trace the operands back through their reaching definitions. If a variable has several possible definitions or the definitions differ, we leave the pair for manual review. This matters when the compiler reuses a temporary name for a different calculation.

| Result | What it means |
| --- | --- |
| `FIXED` | The analyzer matched the calculation across versions and ruled out overflow in the new version. |
| `INCOMPLETE_PATCH` | The method changed, but the analyzer still flags the same calculation. |
| `INTRODUCED` | A new calculation triggered an alert, or a previously safe calculation now triggers one. |
| `REMOVED` | The method containing the alert is gone. |
| `UNMATCHED` | The analyzer could not pair the calculation across versions, for example after a variable rename. |
| `UNKNOWN` | The solver was inconclusive in at least one version. |
| `unchanged alerts` | The same alerts remain in unchanged methods. Only the count appears in the summary. |

## 3. Efficiency

### Engine Efficiency

| Optimization | Effect |
| --- | --- |
| Use interval analysis to rule out overflow. | Calculations proven safe skip Z3 entirely. |
| Compute reaching definitions on demand. | A single scan needs them only for Stage 2. A diff also uses them to compare operand definitions. |
| Reuse one Z3 process per scan. | Each query starts with fresh constraints without restarting Z3. |
| Stop at the first `SAT` result for a calculation. | Once Z3 finds a possible overflow, the engine skips the remaining uses of that calculation. |
| Cap return-range analysis at eight rounds and each SMT query at five seconds. | Limits analysis time at the cost of potentially wider ranges or inconclusive results. |

### LLM Efficiency

| Optimization | Effect |
| --- | --- |
| Include nearby source lines with `HIGH` alerts when available. | The LLM can inspect nearby checks without opening the file. |
| Group `ADVISORY` alerts by method and sink type in default mode. | The LLM can review a shared guard once for all the calculations it covers. |
| Read independent files in parallel. | The LLM can gather missing context in one round. |
| Show only a count for unchanged alerts in `--diff`. | The LLM can focus on changed and unresolved findings. |

## 4. Evaluation

### Reproduction

We used OpenJDK 17.0.18, Gradle 9.7.1 and Z3 5.4.1. With JDK 17 and Z3 on the path, run the following from the repository root.

```bash
GRADLE_USER_HOME="$PWD/.runtime/gradle-home" ./engine/gradlew -p engine check fatJar --no-daemon
./scripts/run.sh examples/OverflowDemo.java
./scripts/run.sh examples/before/Allocation.java
./scripts/run.sh examples/after/Allocation.java
./scripts/run.sh --diff examples/before/Allocation.java examples/after/Allocation.java
```

All 12 [synthetic cases](../engine/tests/soc/SyntheticSamples.java) passed, along with the [single-file and version comparison tests](../engine/tests/soc/SelfTest.java).

### How much work does each stage do?

In default mode, Stage 1 ruled out overflow for 4 of 17 operations across the three inputs. Z3 checked the remaining 13 and ruled out 3 more.

| Input | Candidates | Safe in Stage 1 | SMT queries | UNSAT | SAT | UNKNOWN |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| [OverflowDemo](../examples/OverflowDemo.java) | 4 | 1 | 3 | 1 | 2 | 0 |
| [Allocation before](../examples/before/Allocation.java) | 6 | 0 | 6 | 1 | 5 | 0 |
| [Allocation after](../examples/after/Allocation.java) | 7 | 3 | 4 | 1 | 3 | 0 |

In `reserveCapacity`, Stage 1 proves that `Integer.MAX_VALUE - buf.length` fits in an `int`. Stage 2 uses the guard `extra <= Integer.MAX_VALUE - buf.length` to prove that `buf.length + extra` also fits.

### What changed across versions?

The alert count fell from five to three, even with a new alert in `raster`. The diff marks `guarded` as `FIXED` because it checks `n` before doubling it. It marks `clamped` as `INCOMPLETE_PATCH` because `n * 2` can overflow before `Math.max` runs.
