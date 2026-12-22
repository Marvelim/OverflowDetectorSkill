# Installation Guide

Install `OverflowDetectorSkill` as `<skills-dir>/overflow-detector/`. The engine uses JDK 17+, Tai-e 0.5.4 and Z3.

Repository:

- `https://github.com/Marvelim/OverflowDetectorSkill`

Raw files for this skill:

- `https://raw.githubusercontent.com/Marvelim/OverflowDetectorSkill/main/SKILL.md`
- `https://raw.githubusercontent.com/Marvelim/OverflowDetectorSkill/main/INSTALL.md`
- `https://raw.githubusercontent.com/Marvelim/OverflowDetectorSkill/main/README.md`
- `https://raw.githubusercontent.com/Marvelim/OverflowDetectorSkill/main/LICENSE`

## Runtime isolation

Keep the skill's runtime settings, local tools and Gradle cache in `<skills-dir>/overflow-detector/.runtime/` or use Docker. Leave shell profiles, system Java settings, the host Gradle cache and existing Tai-e installations unchanged. Run the engine through `scripts/run.sh`, which loads `.runtime/env.sh` for that process.

## For Humans

Copy and paste this prompt to your LLM agent:

```text
Install and validate the `overflow-detector` skill using this guide:
https://raw.githubusercontent.com/Marvelim/OverflowDetectorSkill/main/INSTALL.md
```

## For LLM Agents

1. Detect the host agent family.
Use one of these four supported families: `Codex`, `Antigravity`, `Claude Code`, or `OpenCode`.

Identify the agent from its environment or configuration files.
- choose `Codex` if the environment, docs, or local paths clearly refer to `Codex`, `CODEX_HOME`, or `~/.codex`
- choose `Antigravity` if the environment, docs, or local paths clearly refer to `Antigravity`, `.gemini/antigravity`, or `~/.gemini/config`
- choose `Claude Code` if the environment, docs, or local paths clearly refer to `Claude Code` or `~/.claude`
- choose `OpenCode` if the environment, docs, or local paths clearly refer to `OpenCode` or `~/.config/opencode`
- if another AgentSkills-compatible host uses `.agents/skills`, treat it under the `.agents/skills` convention; if signals conflict or no family can be identified, stop and report the blocker instead of guessing

2. Resolve the default local skills directory for that family.
Use these defaults:
- `Codex` -> `~/.agents/skills/` (or `$CODEX_HOME/skills/` if `CODEX_HOME` is explicitly set and uses it)
- `Antigravity` -> `~/.agents/skills/` (shared global AgentSkills root; `~/.gemini/config/skills/` or workspace `.agents/skills/` are also natively discovered by Antigravity if the user prefers scoped install)
- `Claude Code` -> `~/.claude/skills/`
- `OpenCode` -> `~/.config/opencode/skills/`

3. Clone or update the repository into `<skills-dir>/overflow-detector/`:

```bash
mkdir -p "<skills-dir>"
if [ -d "<skills-dir>/overflow-detector/.git" ]; then
  git -C "<skills-dir>/overflow-detector" pull --ff-only
else
  git clone https://github.com/Marvelim/OverflowDetectorSkill.git "<skills-dir>/overflow-detector"
fi
chmod +x "<skills-dir>/overflow-detector/engine/gradlew" "<skills-dir>/overflow-detector/scripts/"*.sh
mkdir -p "<skills-dir>/overflow-detector/.runtime"
```

4. Choose a runtime based on the tools available on the host.

### Path A — Install a local JDK and Z3

- **With `micromamba` or `conda`**:
  ```bash
  # Use micromamba if installed, otherwise conda
  conda create -y -p "<skills-dir>/overflow-detector/.runtime/env" -c conda-forge openjdk=17 z3
  ```
  Resolve `JDK17_HOME` carefully (conda-forge places the JDK under `lib/jvm` on macOS/Linux):
  ```bash
  ENV_PREFIX="<skills-dir>/overflow-detector/.runtime/env"
  if [ -x "$ENV_PREFIX/lib/jvm/bin/javac" ]; then
    JDK17_HOME="$ENV_PREFIX/lib/jvm"
  else
    JDK17_HOME="$ENV_PREFIX"
  fi
  JAVA_BIN="$JDK17_HOME/bin/java"
  Z3_PATH="$ENV_PREFIX/bin/z3"
  ```

- **Without `conda`/`micromamba`, using keg-only / portable binaries**:
  - **macOS (Homebrew keg-only)**: `brew install openjdk@17 z3` (leave the JDK unlinked). Resolve `JDK17_HOME="$(brew --prefix openjdk@17)/libexec/openjdk.jdk/Contents/Home"`, `JAVA_BIN="$JDK17_HOME/bin/java"`, and `Z3_PATH="$(brew --prefix z3)/bin/z3"`.
  - **Portable tarball fallback (macOS/Linux)**: Download Adoptium Temurin 17 JDK archive and extract it into `<skills-dir>/overflow-detector/.runtime/jdk/`, and place a standalone `z3` binary into `<skills-dir>/overflow-detector/.runtime/z3/bin/z3`.

### Path B — Use an existing JDK and Z3

Set `JDK17_HOME`, `JAVA_BIN` and `Z3_PATH` to their absolute paths. Verify that `"$JAVA_BIN" -version` and `"$JDK17_HOME/bin/javac" -version` both report version 17 or later and that `"$Z3_PATH" --version` prints the Z3 version.

### Path C — Run in Docker

If the user prefers Docker or local installation is restricted, check that `docker info` succeeds before building the image.

```bash
docker build -t overflow-detector "<skills-dir>/overflow-detector/engine"
```

Write `<skills-dir>/overflow-detector/.runtime/env.sh`:

```bash
OVERFLOW_DETECTOR_MODE="docker"
```

Skip Step 5 and Step 6, and verify in Step 7 using Docker.

5. Write `<skills-dir>/overflow-detector/.runtime/env.sh` (for Path A or Path B):

```bash
OVERFLOW_DETECTOR_MODE="local"
JAVA_HOME="<resolved-JDK17_HOME>"
JAVA_BIN="<resolved-JAVA_BIN>"
Z3_PATH="<resolved-Z3_PATH>"
GRADLE_USER_HOME="<skills-dir>/overflow-detector/.runtime/gradle-home"
```

6. Build the standalone JAR (Path A or B). Gradle bundles Tai-e and its dependencies into `OverflowDetector.jar`.

```bash
JAVA_HOME="<resolved-JDK17_HOME>" \
GRADLE_USER_HOME="<skills-dir>/overflow-detector/.runtime/gradle-home" \
  "<skills-dir>/overflow-detector/engine/gradlew" -p "<skills-dir>/overflow-detector/engine" fatJar --no-daemon
```

Confirm `<skills-dir>/overflow-detector/engine/build/OverflowDetector.jar` exists.

7. Verify engine execution end-to-end:

- **Local isolated mode (Path A / Path B)**:
  ```bash
  "<skills-dir>/overflow-detector/scripts/run.sh" "<skills-dir>/overflow-detector/examples/OverflowDemo.java"
  ```
  Confirm exit code `0` and four candidates. Stage 1 rules out one operation and Stage 2 reports one `UNSAT`, both in `reserveCapacity`. The remaining two sites produce `HIGH` alerts in `allocateImageRaster` and `readSlice`.

- **Docker isolated mode (Path C)**:
  ```bash
  (cd "<skills-dir>/overflow-detector" && ./scripts/run.sh examples/OverflowDemo.java)
  ```
  Confirm exit code `0` and the same `2 HIGH` alerts.

8. Verify skill installation and discoverability:
- Confirm `<skills-dir>/overflow-detector/SKILL.md`, `README.md`, `LICENSE`, and `scripts/run.sh` exist directly inside `<skills-dir>/overflow-detector/`.
- If the host exposes a skill list or installed-skill view, reload/refresh it and confirm `overflow-detector` appears there (`discoverability-confirmed`). Otherwise, confirm exact folder placement (`path-validated`).

9. Report the final result with:
- detected agent family
- resolved skills directory & installed skill path (`<skills-dir>/overflow-detector`)
- `runtime mode` (`isolated-local`, `isolated-docker`, or `blocked`)
- `jdk status` (`isolated-ready`, `docker-only`, or `unavailable`) and the selected Java path
- `z3 status` (`isolated-ready`, `docker-only`, or `unavailable`)
- `engine status` (`built-and-verified`, `docker-verified`, or `unbuilt`)
- `install result` (`strictly validated`, `path-validated`, or `incomplete`)

## Validation Standard

An installation counts as `strictly validated` only if all of the following are true:

- `<skills-dir>/overflow-detector/SKILL.md`, `README.md`, `LICENSE`, and `scripts/run.sh` exist
- `engine status` is `built-and-verified` or `docker-verified` (smoke test on `examples/OverflowDemo.java` passed with exit code `0`)
- no host shell profile or global `java` / `tai-e` installation was overwritten
- `overflow-detector` is `discoverability-confirmed` by the host agent

If the host agent does not expose a runtime skill-list check, report `path-validated` once all file, isolation, and smoke-test checks pass. If the engine failed to build or Z3/JDK 17+ is unavailable and Docker is unavailable, report `incomplete` and state the exact missing prerequisite.
