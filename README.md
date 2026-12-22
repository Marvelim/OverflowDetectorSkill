**[Project Report · PKU Software Analysis, Fall 2026](docs/report.md)**

<div align="center">

# 🛡️ OverflowDetectorSkill

*Review Java `int` arithmetic with your coding agent.*

[Single-file example](examples/OverflowDemo.java)

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![AgentSkills](https://img.shields.io/badge/AgentSkills-Standard-green)](https://agentskills.io)
[![Agents](https://img.shields.io/badge/Works%20with-Codex%20%7C%20Antigravity%20%7C%20Claude%20Code%20%7C%20OpenCode-blueviolet)](#install)

</div>

---

## Why?

In Java, adding two positive `int` values can produce a negative result without throwing an exception. If `offset + length` overflows this way, the check `offset + length <= buffer.length` can accept an invalid range.

**Static analysis finds where overflow can happen.** The analyzer checks 32-bit arithmetic against branch conditions and can show concrete values that make a calculation overflow.

**The LLM checks whether it’s a bug.** A caller may already rule out those values, or the code may rely on wraparound, as in a `hashCode()` implementation. The LLM reviews the surrounding code and callers to tell these cases apart. When asked to fix a confirmed bug, it follows the method’s existing error-handling conventions and reruns the analyzer with `--diff` to verify the patch.

---

## Install

Paste this into **Codex**, **Antigravity**, **Claude Code**, or **OpenCode**:

```text
Fetch and follow instructions from:
https://raw.githubusercontent.com/Marvelim/OverflowDetectorSkill/main/INSTALL.md
```

The installer stores runtime settings in the skill’s `.runtime/` directory. It also supports Docker.

---

## Quick Start

Just ask your agent naturally:

- **Find & fix bugs**: `"Use overflow-detector to find int overflow bugs in this project, fix them, and verify with --diff."`
- **Audit only**: `"Use overflow-detector to audit this Java project for int overflow bugs and write a report."`
- **Verify a PR / patch**: `"Compare the old and new versions with overflow-detector --diff and explain which changes still need review."`

---

## Examples

### Single file · [OverflowDemo.java](examples/OverflowDemo.java)

> Use overflow-detector to review `examples/OverflowDemo.java`. Explain which calculations are safe and which need a closer look.

The demo contains three methods. The analyzer flags `allocateImageRaster` and `readSlice`. In `reserveCapacity`, [Stage 2](docs/report.md#stage-2--check-each-use-under-its-own-conditions) uses the check on remaining capacity to prove that the addition is safe.

### Fix and verify · Allocation.java · [Before](examples/before/Allocation.java#L2-L4) → [After](examples/after/Allocation.java#L2-L5)

> Make a copy of `examples/before/Allocation.java`. Use overflow-detector to find and fix the overflow in `guarded` only. Reject invalid sizes with `IllegalArgumentException` and verify the change with `--diff`.

For `n = 1_073_741_824`, doubling `n` wraps to `Integer.MIN_VALUE`. The fix checks the input before multiplying.

```diff
 static byte[] guarded(int n) {
+    if (n < 0 || n > Integer.MAX_VALUE / 2) throw new IllegalArgumentException();
     return new byte[n * 2];
 }
```

Running `--diff` on this one-line fix gives **1 FIXED · 0 INCOMPLETE_PATCH · 0 INTRODUCED · 4 unchanged alerts**.

The full [After file](examples/after/Allocation.java) also includes an [incomplete fix](docs/report.md#what-changed-across-versions) in `clamped`.

### Library · [Jackson Protobuf](https://github.com/FasterXML/jackson-dataformats-binary)

> Review the findings for `jackson-dataformat-protobuf`. Group related alerts and explain which conclusions depend on code outside the parser.

Pass the matching `jackson-core` JAR via `--cp` so the engine can [trace calls across methods](docs/report.md#interprocedural-analysis), including calls to error handlers inherited by `ProtobufParser`.

---

## Standalone CLI

With JDK 17 and Z3 on your `PATH`, run these commands from the repository root. The Gradle `check` task runs the synthetic cases and compares two versions of a Java source file.

```bash
GRADLE_USER_HOME="$PWD/.runtime/gradle-home" ./engine/gradlew -p engine check fatJar --no-daemon
./scripts/run.sh examples/OverflowDemo.java
./scripts/run.sh --diff examples/before/Allocation.java examples/after/Allocation.java
```

The demo produces two HIGH alerts. See the [evaluation](docs/report.md#4-evaluation) for the results from both analysis stages.

By default, the engine checks calculations used for sizes and bounds. Add `--all` to check each supported `int` operation where it executes, including arithmetic in return values, counters, and field updates.

```bash
./scripts/run.sh --all MyClass.java                                # Include arithmetic outside size and bounds checks
./scripts/run.sh target.jar --cp dep.jar --src src/                # Embed ±2-line source snippets for HIGH alerts
./scripts/run.sh --diff old.jar new.jar [--cp dep.jar]             # Compare findings across versions
./scripts/run.sh --all --diff before.java after.java               # Apply the same broader scope to both versions
```

---

## Docs

- **[SKILL.md](SKILL.md)**: Agent workflow and report format
- **[INSTALL.md](INSTALL.md)**: Isolated install and validation guide
- **[Project report](docs/report.md)** covers the architecture, analysis techniques, and efficiency of the skill.
