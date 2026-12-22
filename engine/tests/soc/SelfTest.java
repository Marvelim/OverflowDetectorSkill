package soc;

import pascal.taie.World;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JMethod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Zero-dependency end-to-end self-test verifying Stage 1 and Stage 2 verdicts
 * on SyntheticSamples.
 */
public final class SelfTest {

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length < 1) {
            throw new IllegalArgumentException("Usage: SelfTest <test-classes-dir>");
        }
        String classesDir = args[0];
        String z3Path = System.getenv("Z3_PATH");
        if (z3Path == null || z3Path.isBlank()) {
            z3Path = "z3";
        }

        pascal.taie.Main.buildWorld("-scope=APP", "-acp", classesDir);
        List<JClass> allClasses = World.get().getClassHierarchy().applicationClasses().toList();
        List<JClass> targetClasses = allClasses.stream()
                .filter(c -> c.getName().equals("soc.SyntheticSamples")
                        || c.getName().startsWith("soc.SyntheticSamples$"))
                .toList();
        if (targetClasses.isEmpty()) {
            throw new AssertionError("Expected soc.SyntheticSamples classes, found 0");
        }

        Summaries summaries = new Summaries(targetClasses, allClasses);
        IntervalAnalysis.computeReturnSummaries(summaries);

        Map<String, String> verdicts = new HashMap<>();
        try (SmtVerifier verifier = new SmtVerifier(z3Path)) {
            for (JMethod m : summaries.cfgs.keySet()) {
                if (!m.getDeclaringClass().getName().equals("soc.SyntheticSamples")) continue;
                if (m.getName().equals("<init>")) continue;
                List<Summaries.Candidate> cands = summaries.discoverCandidates(m);
                IntervalAnalysis.Result stage1 = IntervalAnalysis.analyze(summaries.cfgs.get(m), summaries.returnIntervals);

                String verdict = "NO_CANDIDATE";
                for (Summaries.Candidate c : cands) {
                    Interval exact = stage1.evalCandidateExact(c.stmt());
                    if (exact.fitsInt32()) {
                        verdict = "STAGE1_SAFE";
                    } else {
                        SmtVerifier.VerificationResult r = verifier.verify(c, stage1);
                        verdict = "STAGE2_" + r.status();
                        if (r.status() == SmtVerifier.Status.SAT) {
                            break;
                        }
                    }
                }
                verdicts.put(m.getName(), verdict);
                System.out.printf("  %-28s -> %s%n", m.getName(), verdict);
            }
        }

        expect(verdicts, "safePrimitiveAdd", "STAGE1_SAFE");
        expect(verdicts, "safeBitmaskShift", "STAGE1_SAFE");
        expect(verdicts, "safeLoopBound", "STAGE1_SAFE");
        expect(verdicts, "safeMul2Guard", "STAGE2_UNSAT");
        expect(verdicts, "buggyMul4GuardBypass", "STAGE2_SAT");
        expect(verdicts, "buggyLeftShift", "STAGE2_SAT");
        expect(verdicts, "buggyNegativeUnderflow", "STAGE2_SAT");
        expect(verdicts, "buggyReassignedAfterGuard", "STAGE2_SAT");
        expect(verdicts, "buggyVirtualOverrideReturn", "STAGE2_SAT");
        expect(verdicts, "buggyOverflowInCatchBlock", "STAGE2_SAT");
        expect(verdicts, "buggyTryCatchNotAlwaysThrows", "STAGE2_SAT");
        expect(verdicts, "safeMultiHopReturnSummary", "STAGE1_SAFE");

        verifyPatchDiff(z3Path);
        verifySingleJavaSource(z3Path);

        System.out.println("All 12 synthetic self-tests, source diff and single-file analysis passed!");
    }

    private static void verifySingleJavaSource(String z3Path) throws IOException, InterruptedException {
        Path tmpDir = Files.createTempDirectory("overflow-detector-selftest-");
        try {
            Path src = tmpDir.resolve("SingleFileSample.java");
            Files.writeString(src, """
                    public class SingleFileSample {
                        public static byte[] badAlloc(int[] input) {
                            if (input.length * 4 < input.length) throw new IllegalArgumentException();
                            return new byte[input.length * 4];
                        }
                        public static byte[] safeAlloc(short[] input) {
                            if (input.length * 2 < input.length) throw new IllegalArgumentException();
                            return new byte[input.length * 2];
                        }
                    }
                    """, StandardCharsets.UTF_8);
            PatchDiff.JarAnalysis res = Main.analyzeJar(src.toString(), null, z3Path);
            if (res.stats().smtSat() != 1 || res.stats().smtUnsat() != 1) {
                throw new AssertionError("Expected 1 SAT and 1 UNSAT for .java input, got: " + res.stats());
            }
        } finally {
            Files.deleteIfExists(tmpDir.resolve("SingleFileSample.java"));
            Files.deleteIfExists(tmpDir);
        }
    }

    private static void verifyPatchDiff(String z3Path) throws IOException, InterruptedException {
        PatchDiff.DiffReport report = PatchDiff.compare(
                Main.analyzeJar("../examples/before/Allocation.java", null, z3Path),
                Main.analyzeJar("../examples/after/Allocation.java", null, z3Path)
        );
        Map<String, String> verdicts = new HashMap<>();
        for (var entries : List.of(report.fixed(), report.incompletePatches(), report.introduced(), report.unresolved())) {
            for (var entry : entries) {
                verdicts.put(entry.methodKey(), entry.kind().name());
            }
        }
        expect(verdicts, "Allocation.byte[] guarded(int)", "FIXED");
        expect(verdicts, "Allocation.byte[] clamped(int,int)", "INCOMPLETE_PATCH");
        expect(verdicts, "Allocation.byte[] replaced(int,int)", "UNMATCHED");
        expect(verdicts, "Allocation.byte[] checked(int)", "UNMATCHED");
        expect(verdicts, "Allocation.byte[] raster(int,int)", "INTRODUCED");
        if (report.unchangedAlerts() != 1) {
            throw new AssertionError("Unexpected PatchDiff counts: " + report);
        }
    }

    private static void expect(Map<String, String> verdicts, String method, String expected) {
        String actual = verdicts.get(method);
        if (!expected.equals(actual)) {
            throw new AssertionError("Method " + method + ": expected " + expected + ", got " + actual);
        }
    }
}
