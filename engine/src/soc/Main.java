package soc;

import pascal.taie.World;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JMethod;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Main {

    public static void main(String[] args) throws IOException, InterruptedException {
        Config cfg = parseArgs(args);
        if (cfg == null) {
            return;
        }

        String z3Version = checkZ3(cfg.z3Path);
        System.out.println("[OverflowDetector] Z3: " + z3Version);
        if (cfg.allArithmetic) {
            System.out.println("[OverflowDetector] --all: checking int arithmetic at each operation");
        }

        PatchDiff.JarAnalysis res = analyzeJar(cfg.targetJar, cfg.extraClasspath, cfg.z3Path,
                cfg.allArithmetic, cfg.diffNewJar != null);
        if (cfg.diffNewJar != null) {
            PatchDiff.JarAnalysis newRes = analyzeJar(cfg.diffNewJar, cfg.extraClasspath, cfg.z3Path,
                    cfg.allArithmetic, true);
            PatchDiff.DiffReport diff = PatchDiff.compare(res, newRes);
            PatchDiff.printReport(diff);
            return;
        }

        Path srcRoot = cfg.srcDir != null
                ? Path.of(cfg.srcDir)
                : (cfg.targetJar.endsWith(".java") ? Path.of(cfg.targetJar) : null);
        Reporter.printFindings(res.findings(), srcRoot);
        Reporter.printSummary(res.stats(), cfg.allArithmetic);
    }

    public static PatchDiff.JarAnalysis analyzeJar(
            String targetJar,
            String extraClasspath,
            String z3Path
    ) throws IOException, InterruptedException {
        return analyzeJar(targetJar, extraClasspath, z3Path, false, true);
    }

    private static PatchDiff.JarAnalysis analyzeJar(
            String targetJar, String extraClasspath, String z3Path, boolean allArithmetic, boolean forDiff
    ) throws IOException, InterruptedException {
        Path rawPath = Path.of(targetJar);
        Path tempCompiledDir = null;
        String analysisTarget = targetJar;
        if (targetJar.endsWith(".java") && Files.isRegularFile(rawPath)) {
            tempCompiledDir = compileJavaFile(rawPath, extraClasspath);
            analysisTarget = tempCompiledDir.resolve("classes").toString();
        }
        try {
            return analyzeCompiledTarget(analysisTarget, rawPath.getFileName().toString(),
                    extraClasspath, z3Path, allArithmetic, forDiff);
        } finally {
            if (tempCompiledDir != null) {
                deleteRecursively(tempCompiledDir);
            }
        }
    }

    private static PatchDiff.JarAnalysis analyzeCompiledTarget(
            String targetJar,
            String displayName,
            String extraClasspath,
            String z3Path,
            boolean allArithmetic,
            boolean forDiff
    ) throws IOException, InterruptedException {
        long t0 = System.nanoTime();
        World.reset();

        Path taieOutputDir = Files.createTempDirectory("overflow-detector-taie-");
        try {
            List<String> taieArgs = new ArrayList<>();
            taieArgs.add("--output-dir");
            taieArgs.add(taieOutputDir.toString());
            taieArgs.add("-scope=APP");
            taieArgs.add("-acp");
            taieArgs.add(targetJar);
            if (extraClasspath != null && !extraClasspath.isEmpty()) {
                taieArgs.add("-cp");
                taieArgs.add(extraClasspath);
            }

            pascal.taie.Main.buildWorld(taieArgs.toArray(String[]::new));
        } finally {
            deleteRecursively(taieOutputDir);
        }

        Set<String> targetClassNames = readTargetClassNames(targetJar);
        List<JClass> allLoadedClasses = World.get().getClassHierarchy().applicationClasses().toList();
        List<JClass> targetClasses = allLoadedClasses.stream()
                .filter(c -> targetClassNames.contains(c.getName()))
                .toList();
        if (targetClasses.isEmpty()) {
            throw new IllegalArgumentException("No target classes loaded from " + displayName
                    + ". Provide a .java file, a compiled classes directory, or a JAR containing classes.");
        }

        // Module 1: Interprocedural summaries
        Summaries summaries = new Summaries(targetClasses, allLoadedClasses, allArithmetic);
        IntervalAnalysis.computeReturnSummaries(summaries);

        // Modules 2 & 3: Stage 1 Interval Analysis + Stage 2 QF_BV SMT Verification
        List<Reporter.Finding> findings = new ArrayList<>();
        Map<String, PatchDiff.MethodSnapshot> methodSnapshots = new LinkedHashMap<>();
        int totalCandidates = 0;
        int stage1Safe = 0;
        int smtQueries = 0;
        int smtUnsat = 0;
        int smtSat = 0;
        int smtUnknown = 0;
        int highAlerts = 0;
        int advisoryAlerts = 0;
        long z3Nanos = 0;

        try (SmtVerifier verifier = new SmtVerifier(z3Path)) {
            for (JMethod m : summaries.cfgs.keySet()) {
                String mKey = m.getDeclaringClass().getName() + "." + m.getSubsignature();
                String fp = PatchDiff.fingerprint(summaries.methodIRs.get(m));
                List<Summaries.Candidate> cands = summaries.discoverCandidates(m);
                if (cands.isEmpty()) {
                    methodSnapshots.put(mKey, new PatchDiff.MethodSnapshot(mKey, fp, List.of()));
                    continue;
                }
                IntervalAnalysis.Result stage1 = IntervalAnalysis.analyze(summaries.cfgs.get(m), summaries.returnIntervals);
                Map<Stmt, List<Summaries.Candidate>> usesBySite = new LinkedHashMap<>();
                for (var use : cands) {
                    usesBySite.computeIfAbsent(use.stmt(), k -> new ArrayList<>()).add(use);
                }
                List<PatchDiff.SiteRecord> siteRecords = new ArrayList<>(usesBySite.size());

                for (var uses : usesBySite.values()) {
                    Summaries.Candidate cand = uses.get(0);
                    totalCandidates++;
                    Interval exact = stage1.evalCandidateExact(cand.stmt());
                    String exprStr = cand.stmt().getRValue().toString();
                    List<String> sources = forDiff
                            ? PatchDiff.operandSources(summaries.cfgs.get(m), cand.stmt()) : List.of();
                    int line = cand.stmt().getLineNumber();

                    if (exact.fitsInt32()) {
                        stage1Safe++;
                        siteRecords.add(new PatchDiff.SiteRecord(
                                mKey, line, exprStr, sources, cand.sinkKind(), cand.tier(),
                                PatchDiff.Outcome.STAGE1_SAFE, exact.toString(), List.of(), ""));
                        continue;
                    }

                    long z0 = System.nanoTime();
                    // One verdict per expression. All uses must be UNSAT to discharge it.
                    SmtVerifier.VerificationResult smt = null;
                    for (var use : uses) {
                        smtQueries++;
                        var result = verifier.verify(use, stage1);
                        if (smt == null || result.status() != SmtVerifier.Status.UNSAT) {
                            smt = result;
                            cand = use;
                        }
                        if (result.status() == SmtVerifier.Status.SAT) break;
                    }
                    z3Nanos += (System.nanoTime() - z0);

                    switch (smt.status()) {
                        case UNSAT -> {
                            smtUnsat++;
                            siteRecords.add(new PatchDiff.SiteRecord(
                                    mKey, line, exprStr, sources, cand.sinkKind(), cand.tier(),
                                    PatchDiff.Outcome.STAGE2_UNSAT, exact.toString(), smt.guards(), ""));
                        }
                        case SAT -> {
                            smtSat++;
                            findings.add(new Reporter.Finding(cand, exact, smt));
                            if (cand.tier() == Summaries.Tier.HIGH) highAlerts++;
                            else advisoryAlerts++;
                            siteRecords.add(new PatchDiff.SiteRecord(
                                    mKey, line, exprStr, sources, cand.sinkKind(), cand.tier(),
                                    PatchDiff.Outcome.STAGE2_SAT, exact.toString(),
                                    smt.guards(), Reporter.formatWitness(smt)));
                        }
                        case UNKNOWN -> {
                            smtUnknown++;
                            findings.add(new Reporter.Finding(cand, exact, smt));
                            if (cand.tier() == Summaries.Tier.HIGH) highAlerts++;
                            else advisoryAlerts++;
                            siteRecords.add(new PatchDiff.SiteRecord(
                                    mKey, line, exprStr, sources, cand.sinkKind(), cand.tier(),
                                    PatchDiff.Outcome.STAGE2_UNKNOWN, exact.toString(), smt.guards(), ""));
                        }
                    }
                }
                methodSnapshots.put(mKey, new PatchDiff.MethodSnapshot(mKey, fp, siteRecords));
            }
        }

        int sinkParamMethods = (int) summaries.sinkParams.values().stream().filter(b -> !b.isEmpty()).count();
        long totalMs = (System.nanoTime() - t0) / 1_000_000L;
        Reporter.Stats stats = new Reporter.Stats(
                displayName,
                targetClasses.size(),
                summaries.cfgs.size(),
                summaries.alwaysThrows.size(),
                sinkParamMethods,
                summaries.returnIntervals.size(),
                totalCandidates,
                stage1Safe,
                smtQueries,
                smtUnsat,
                smtSat,
                smtUnknown,
                highAlerts,
                advisoryAlerts,
                z3Nanos / 1_000_000L,
                totalMs
        );
        return new PatchDiff.JarAnalysis(stats, methodSnapshots, findings);
    }

    private static final Pattern PUBLIC_CLASS = Pattern.compile(
            "\\bpublic\\s+(?:final\\s+|abstract\\s+)?class\\s+([A-Za-z_$][A-Za-z0-9_$]*)");

    private static Path compileJavaFile(Path javaFile, String extraClasspath) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("JDK compiler (javac) not found; compiling .java requires JDK 17+.");
        }
        Path tmpDir = Files.createTempDirectory("overflow-detector-javac-");
        Path classesDir = Files.createDirectory(tmpDir.resolve("classes"));
        Path compileSource = javaFile;
        String content = Files.readString(javaFile, StandardCharsets.UTF_8);
        Matcher m = PUBLIC_CLASS.matcher(content);
        if (m.find() && !(m.group(1) + ".java").equals(javaFile.getFileName().toString())) {
            compileSource = tmpDir.resolve(m.group(1) + ".java");
            Files.writeString(compileSource, content, StandardCharsets.UTF_8);
        }
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        List<String> opts = new ArrayList<>();
        opts.add("-g");
        opts.add("-d");
        opts.add(classesDir.toString());
        if (extraClasspath != null && !extraClasspath.isEmpty()) {
            opts.add("-cp");
            opts.add(extraClasspath);
        }
        boolean ok;
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diags, Locale.ROOT, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fm.getJavaFileObjects(compileSource.toFile());
            ok = Boolean.TRUE.equals(compiler.getTask(null, fm, diags, opts, null, units).call());
        }
        if (!ok) {
            deleteRecursively(tmpDir);
            StringBuilder err = new StringBuilder();
            for (Diagnostic<? extends JavaFileObject> d : diags.getDiagnostics()) {
                if (d.getKind() == Diagnostic.Kind.ERROR) {
                    err.append("Line ").append(d.getLineNumber())
                            .append(": ").append(d.getMessage(Locale.ROOT)).append('\n');
                }
            }
            throw new IllegalStateException("Failed to compile " + javaFile + ":\n" + err.toString().trim());
        }
        return tmpDir;
    }

    private static void deleteRecursively(Path dir) throws IOException {
        try (var stream = Files.walk(dir)) {
            for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static Set<String> readTargetClassNames(String pathStr) throws IOException {
        File f = new File(pathStr);
        Set<String> names = new HashSet<>();
        if (f.isDirectory()) {
            Path root = f.toPath();
            try (var stream = java.nio.file.Files.walk(root)) {
                stream.filter(p -> p.toString().endsWith(".class") && !p.endsWith("module-info.class"))
                        .forEach(p -> {
                            String rel = root.relativize(p).toString();
                            names.add(rel.substring(0, rel.length() - 6).replace(File.separatorChar, '.'));
                        });
            }
            return names;
        }
        try (JarFile jar = new JarFile(f)) {
            jar.stream()
                    .map(e -> e.getName())
                    .filter(n -> n.endsWith(".class") && !n.endsWith("module-info.class"))
                    .map(n -> n.substring(0, n.length() - 6).replace('/', '.'))
                    .forEach(names::add);
        }
        return names;
    }

    private static String checkZ3(String z3Path) throws IOException, InterruptedException {
        Process proc = new ProcessBuilder(z3Path, "--version").redirectErrorStream(true).start();
        String output;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
            output = reader.readLine();
        }
        int code = proc.waitFor();
        if (code != 0 || output == null) {
            throw new IllegalStateException("Failed to execute Z3 at '" + z3Path + "' (exit=" + code + ")");
        }
        return output.trim();
    }

    private static Config parseArgs(String[] args) {
        if (args.length == 0) {
            printUsage();
            return null;
        }
        String targetJar = null;
        String diffNewJar = null;
        String extraCp = null;
        String srcDir = null;
        boolean allArithmetic = false;
        String z3Path = System.getenv("Z3_PATH");
        if (z3Path == null || z3Path.isBlank()) {
            z3Path = "z3";
        }

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "-h", "--help" -> {
                    printUsage();
                    return null;
                }
                case "--all" -> allArithmetic = true;
                case "--diff" -> {
                    targetJar = requireValue(args, ++i, "--diff <old>");
                    diffNewJar = requireValue(args, ++i, "--diff <new>");
                }
                case "--cp" -> extraCp = requireValue(args, ++i, "--cp");
                case "--src" -> srcDir = requireValue(args, ++i, "--src");
                default -> {
                    if (arg.startsWith("-") || targetJar != null) {
                        throw new IllegalArgumentException("Unknown argument: " + arg);
                    }
                    targetJar = arg;
                }
            }
        }
        if (targetJar == null) {
            throw new IllegalArgumentException("Missing target (.jar / classes-dir / .java, or --diff)");
        }
        if (!new File(targetJar).exists()) {
            throw new IllegalArgumentException("Target not found: " + targetJar);
        }
        if (diffNewJar != null && !new File(diffNewJar).exists()) {
            throw new IllegalArgumentException("New target not found: " + diffNewJar);
        }
        if (srcDir != null && !new File(srcDir).exists()) {
            throw new IllegalArgumentException("Source directory not found: " + srcDir);
        }
        return new Config(targetJar, diffNewJar, extraCp, srcDir, z3Path, allArithmetic);
    }

    private static String requireValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[index];
    }

    private static void printUsage() {
        System.out.println("""
                Usage:
                  java -jar OverflowDetector.jar [--all] <target.jar|classes-dir|file.java> [--cp <p1:p2>] [--src <src-dir>]
                  java -jar OverflowDetector.jar [--all] --diff <old> <new> [--cp <p1:p2>]

                Options:
                  --all                Check all int arithmetic that can overflow (default: sizes and bounds)
                  --diff <old> <new>   Compare two versions (.jar, classes-dir, or .java)
                  --cp <p1:p2>         Extra library classpath JARs (not reported)
                  --src <src-dir>      Source root to embed inline ±2 line snippets for HIGH alerts
                  -h, --help           Show this help message
                """);
    }

    private record Config(
            String targetJar,
            String diffNewJar,
            String extraClasspath,
            String srcDir,
            String z3Path,
            boolean allArithmetic
    ) {}
}
