package soc;

import pascal.taie.language.classes.JMethod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Module 4: Tiered finding formatter and evaluation metrics summary reporter.
 */
public final class Reporter {

    private static final int CONTEXT_RADIUS = 2;

    public record Finding(
            Summaries.Candidate candidate,
            Interval exactInterval,
            SmtVerifier.VerificationResult smt
    ) {}

    public record Stats(
            String jarName,
            int targetClasses,
            int targetMethods,
            int alwaysThrowsCount,
            int sinkParamMethods,
            int returnSummaryCount,
            int totalCandidates,
            int stage1Safe,
            int smtQueries,
            int smtUnsat,
            int smtSat,
            int smtUnknown,
            int highAlerts,
            int advisoryAlerts,
            long z3ElapsedMs,
            long totalElapsedMs
    ) {}

    public static void printFindings(List<Finding> findings) {
        printFindings(findings, null);
    }

    public static void printFindings(List<Finding> findings, Path srcRoot) {
        Map<String, List<Finding>> byFile = new LinkedHashMap<>();
        List<Finding> advisory = new ArrayList<>();
        for (Finding f : findings) {
            Summaries.Candidate c = f.candidate();
            if (c.tier() == Summaries.Tier.ADVISORY && !c.atOperation()) {
                advisory.add(f);
            } else {
                String outer = outerClassName(c.method().getDeclaringClass().getName());
                byFile.computeIfAbsent(outer, k -> new ArrayList<>()).add(f);
            }
        }

        Map<Path, List<String>> srcCache = new HashMap<>();
        for (Map.Entry<String, List<Finding>> entry : byFile.entrySet()) {
            List<Finding> group = entry.getValue();
            group.sort(Comparator.comparingInt(f -> f.candidate().stmt().getLineNumber()));
            Path srcFile = (srcRoot != null) ? resolveSourceFile(srcRoot, entry.getKey()) : null;
            List<String> srcLines = (srcFile != null) ? loadLines(srcFile, srcCache) : null;

            int lastSnippetLine = -1;
            for (Finding f : group) {
                Summaries.Candidate c = f.candidate();
                JMethod m = c.method();
                int line = c.stmt().getLineNumber();
                String status = f.smt().status() + " (QF_BV)";

                System.out.printf("[%s] %s %s.%s (line %d)%n",
                        c.tier(), status,
                        m.getDeclaringClass().getName(),
                        m.getSubsignature(),
                        line);
                String use = c.atOperation() ? "" : "  (flows into: " + c.sinkKind() + ")";
                System.out.printf("  expr     : %s%s%n", c.stmt().getRValue(), use);
                if (f.smt().status() == SmtVerifier.Status.SAT) {
                    System.out.printf("  witness  : %s%n", formatWitness(f.smt()));
                }
                if (srcLines != null && line > 0 && line <= srcLines.size() && line != lastSnippetLine) {
                    printSnippet(srcLines, line);
                    lastSnippetLine = line;
                }
            }
        }

        // Compact grouped summary for ADVISORY findings
        if (!advisory.isEmpty()) {
            Map<String, List<Finding>> advGroups = new LinkedHashMap<>();
            for (Finding f : advisory) {
                Summaries.Candidate c = f.candidate();
                JMethod m = c.method();
                String key = m.getDeclaringClass().getName() + "." + m.getSubsignature()
                        + " | " + c.sinkKind();
                advGroups.computeIfAbsent(key, k -> new ArrayList<>()).add(f);
            }
            System.out.printf("--- ADVISORY Summary (%d alerts in %d methods) ---%n",
                    advisory.size(), advGroups.size());
            for (Map.Entry<String, List<Finding>> e : advGroups.entrySet()) {
                List<Finding> g = e.getValue();
                Set<Integer> lines = new LinkedHashSet<>();
                for (Finding f : g) {
                    lines.add(f.candidate().stmt().getLineNumber());
                }
                String sampleExpr = g.get(0).candidate().stmt().getRValue().toString();
                System.out.printf("[ADVISORY x%d] %s | lines %s | e.g. %s%n",
                        g.size(), e.getKey(), lines, sampleExpr);
            }
        }
    }

    private static String outerClassName(String className) {
        int idx = className.indexOf('$');
        return idx >= 0 ? className.substring(0, idx) : className;
    }

    private static Path resolveSourceFile(Path srcRoot, String outerClassName) {
        if (Files.isRegularFile(srcRoot) && srcRoot.toString().endsWith(".java")) {
            return srcRoot;
        }
        String rel = outerClassName.replace('.', '/') + ".java";
        Path direct = srcRoot.resolve(rel);
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        Path maven = srcRoot.resolve("src/main/java").resolve(rel);
        if (Files.isRegularFile(maven)) {
            return maven;
        }
        return null;
    }

    private static List<String> loadLines(Path file, Map<Path, List<String>> cache) {
        if (cache.containsKey(file)) {
            return cache.get(file);
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            cache.put(file, lines);
            return lines;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read source file " + file, e);
        }
    }

    private static void printSnippet(List<String> lines, int focusLine) {
        int start = Math.max(1, focusLine - CONTEXT_RADIUS);
        int end = Math.min(lines.size(), focusLine + CONTEXT_RADIUS);
        for (int ln = start; ln <= end; ln++) {
            String marker = (ln == focusLine) ? ">" : " ";
            System.out.printf("  %s %4d | %s%n", marker, ln, lines.get(ln - 1));
        }
    }

    public static void printSummary(Stats s) {
        printSummary(s, false);
    }

    public static void printSummary(Stats s, boolean allArithmetic) {
        String pruneRate = s.totalCandidates() == 0
                ? "N/A"
                : String.format("%.1f%%", 100.0 * s.stage1Safe() / s.totalCandidates());
        System.out.println("------------------------------------------------------------");
        System.out.printf("Target           : %s (%d classes, %d methods)%n",
                s.jarName(), s.targetClasses(), s.targetMethods());
        System.out.printf("Summaries        : alwaysThrows=%d, sinkParamMethods=%s, returnIntervals=%d%n",
                s.alwaysThrowsCount(), allArithmetic ? "skipped" : s.sinkParamMethods(), s.returnSummaryCount());
        System.out.printf("Candidates       : %d total | %d proven safe by Stage 1 (%s pruned)%n",
                s.totalCandidates(), s.stage1Safe(), pruneRate);
        if (s.smtQueries() > 0) {
            System.out.printf("Stage 2 (QF_BV)  : %d queries | sites: %d UNSAT (eliminated) | %d SAT | %d UNKNOWN (Z3: %d ms)%n",
                    s.smtQueries(), s.smtUnsat(), s.smtSat(), s.smtUnknown(), s.z3ElapsedMs());
        }
        System.out.printf("Reported Alerts  : %d total (%d HIGH, %d ADVISORY) | Wall time: %d ms%n",
                s.highAlerts() + s.advisoryAlerts(), s.highAlerts(), s.advisoryAlerts(), s.totalElapsedMs());
        System.out.println("------------------------------------------------------------");
    }

    public static String formatWitness(SmtVerifier.VerificationResult r) {
        StringJoiner sj = new StringJoiner(", ");
        for (Map.Entry<String, Integer> e : r.witness().entrySet()) {
            int val = e.getValue();
            sj.add(String.format("%s = %d (0x%08x)", e.getKey(), val, val));
        }
        String inputs = sj.toString();
        String eval = "";
        if (r.op1Val() != null && r.wrappedVal() != null) {
            String operands = r.op2Val() == null ? "operand = " + r.op1Val()
                    : "op1 = " + r.op1Val() + ", op2 = " + r.op2Val();
            eval = String.format("%s -> wrapped = %d (0x%08x)", operands, r.wrappedVal(), r.wrappedVal());
        }
        if (inputs.isEmpty()) return eval;
        if (eval.isEmpty()) return inputs;
        return inputs + " | " + eval;
    }
}
