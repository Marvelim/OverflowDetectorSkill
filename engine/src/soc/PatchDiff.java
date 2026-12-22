package soc;

import pascal.taie.ir.IR;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.Stmt;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Semantic patch-completeness differential verifier (--diff old.jar new.jar).
 * Compares per-method overflow verification outcomes across two JAR versions to
 * distinguish fixed sites, incomplete/bypassable patches, regressions, and
 * unchanged alerts.
 */
public final class PatchDiff {

    public enum Outcome {
        STAGE1_SAFE,
        STAGE2_UNSAT,
        STAGE2_SAT,
        STAGE2_UNKNOWN
    }

    public enum DiffKind {
        FIXED,
        INCOMPLETE_PATCH,
        INTRODUCED,
        REMOVED,
        UNMATCHED,
        UNKNOWN
    }

    public record SiteRecord(
            String methodKey,
            int line,
            String expr,
            List<String> sources,
            String sinkKind,
            Summaries.Tier tier,
            Outcome outcome,
            String intervalStr,
            List<String> guards,
            String witness
    ) {
        public boolean isAlert() {
            return outcome == Outcome.STAGE2_SAT || outcome == Outcome.STAGE2_UNKNOWN;
        }
    }

    public record MethodSnapshot(
            String methodKey,
            String irFingerprint,
            List<SiteRecord> sites
    ) {}

    public record JarAnalysis(
            Reporter.Stats stats,
            Map<String, MethodSnapshot> methods,
            List<Reporter.Finding> findings
    ) {}

    public record DiffEntry(
            DiffKind kind,
            String methodKey,
            String reason,
            SiteRecord oldSite,
            SiteRecord newSite
    ) {}

    public record DiffReport(
            String oldJarName,
            String newJarName,
            List<DiffEntry> fixed,
            List<DiffEntry> incompletePatches,
            List<DiffEntry> introduced,
            List<DiffEntry> unresolved,
            int unchangedAlerts
    ) {}

    private static String statementText(Stmt s) {
        // Invoke.toString() includes a line number, which can change after a guard is added.
        return s instanceof Invoke inv ? inv.getResult() + "=" + inv.getInvokeExp() : s.toString();
    }

    public static String fingerprint(IR ir) {
        StringBuilder sb = new StringBuilder().append(ir.getParams()).append('\n');
        for (Stmt s : ir.getStmts()) {
            sb.append(statementText(s)).append('\n');
        }
        return sb.toString();
    }

    // Follow unique definitions so that a reused temporary name cannot hide changed inputs.
    // An empty list means that the origin is ambiguous.
    static List<String> operandSources(MethodCFG cfg, Stmt site) {
        List<String> sources = new ArrayList<>();
        sources.add(cfg.ir.getParams().toString());
        BitSet seen = new BitSet();
        ArrayDeque<Stmt> work = new ArrayDeque<>();
        work.add(site);
        while (!work.isEmpty()) {
            Stmt stmt = work.remove();
            for (var use : stmt.getUses()) {
                if (!(use instanceof Var v) || v.isConst()) continue;
                BitSet defs = cfg.getReachingDefs(v, stmt.getIndex());
                if (defs.cardinality() != 1) return List.of();
                int index = defs.nextSetBit(0);
                if (index >= cfg.size || seen.get(index)) continue;
                seen.set(index);
                Stmt def = cfg.stmts.get(index);
                sources.add(statementText(def));
                work.add(def);
            }
        }
        return sources;
    }

    public static DiffReport compare(JarAnalysis oldJar, JarAnalysis newJar) {
        List<DiffEntry> fixed = new ArrayList<>();
        List<DiffEntry> incomplete = new ArrayList<>();
        List<DiffEntry> introduced = new ArrayList<>();
        List<DiffEntry> unresolved = new ArrayList<>();
        int unchanged = 0;

        Set<String> allMethods = new LinkedHashSet<>();
        allMethods.addAll(oldJar.methods().keySet());
        allMethods.addAll(newJar.methods().keySet());

        for (String mKey : allMethods) {
            MethodSnapshot oldM = oldJar.methods().get(mKey);
            MethodSnapshot newM = newJar.methods().get(mKey);

            List<SiteRecord> oldSites = (oldM != null) ? oldM.sites() : List.of();
            List<SiteRecord> newSites = (newM != null) ? newM.sites() : List.of();
            boolean methodModified = (oldM != null && newM != null
                    && !oldM.irFingerprint().equals(newM.irFingerprint()));

            Map<String, List<SiteRecord>> oldByBucket = groupByBucket(oldSites);
            Map<String, List<SiteRecord>> newByBucket = groupByBucket(newSites);
            Set<String> buckets = new LinkedHashSet<>();
            buckets.addAll(oldByBucket.keySet());
            buckets.addAll(newByBucket.keySet());

            for (String bucket : buckets) {
                List<SiteRecord> os = oldByBucket.getOrDefault(bucket, List.of());
                List<SiteRecord> ns = newByBucket.getOrDefault(bucket, List.of());
                int maxLen = Math.max(os.size(), ns.size());

                // A repeated expression in an edited method has no stable positional identity.
                if (methodModified && maxLen > 1 && !os.isEmpty() && !ns.isEmpty()) {
                    for (SiteRecord site : os) {
                        if (site.isAlert()) unresolved.add(unpaired(site, null));
                    }
                    for (SiteRecord site : ns) {
                        if (site.isAlert()) unresolved.add(unpaired(null, site));
                    }
                    continue;
                }

                for (int i = 0; i < maxLen; i++) {
                    SiteRecord o = (i < os.size()) ? os.get(i) : null;
                    SiteRecord n = (i < ns.size()) ? ns.get(i) : null;
                    boolean oAlert = (o != null && o.isAlert());
                    boolean nAlert = (n != null && n.isAlert());

                    if ((o != null && o.outcome() == Outcome.STAGE2_UNKNOWN)
                            || (n != null && n.outcome() == Outcome.STAGE2_UNKNOWN)) {
                        unresolved.add(new DiffEntry(DiffKind.UNKNOWN, mKey, "inconclusive solver result", o, n));
                    } else if (oAlert && newM == null) {
                        unresolved.add(new DiffEntry(DiffKind.REMOVED, mKey, "method removed", o, null));
                    } else if (oAlert && n == null) {
                        unresolved.add(new DiffEntry(DiffKind.UNMATCHED, mKey, "no corresponding candidate", o, null));
                    } else if (methodModified && o != null && n != null && (oAlert || nAlert)
                            && (o.sources().isEmpty() || !o.sources().equals(n.sources()))) {
                        unresolved.add(new DiffEntry(DiffKind.UNMATCHED, mKey, "changed or ambiguous operand sources", o, n));
                    } else if (oAlert && !nAlert) {
                        String reason = n.outcome() == Outcome.STAGE2_UNSAT
                                ? "proven safe (Stage 2 UNSAT)" : "proven safe (Stage 1 interval)";
                        fixed.add(new DiffEntry(DiffKind.FIXED, mKey, reason, o, n));
                    } else if (oAlert && nAlert) {
                        if (methodModified) {
                            String reason = (n.guards().size() > o.guards().size())
                                    ? "more guards, still " + n.outcome()
                                    : "method modified, still " + n.outcome();
                            incomplete.add(new DiffEntry(DiffKind.INCOMPLETE_PATCH, mKey, reason, o, n));
                        } else {
                            unchanged++;
                        }
                    } else if (!oAlert && nAlert) {
                        String reason = (oldM == null)
                                ? "new method"
                                : (o == null ? "new candidate site" : "regressed from " + o.outcome());
                        introduced.add(new DiffEntry(DiffKind.INTRODUCED, mKey, reason, o, n));
                    }
                }
            }
        }

        return new DiffReport(
                oldJar.stats().jarName(),
                newJar.stats().jarName(),
                fixed,
                incomplete,
                introduced,
                unresolved,
                unchanged
        );
    }

    private static DiffEntry unpaired(SiteRecord oldSite, SiteRecord newSite) {
        SiteRecord site = oldSite != null ? oldSite : newSite;
        DiffKind kind = site.outcome() == Outcome.STAGE2_UNKNOWN ? DiffKind.UNKNOWN : DiffKind.UNMATCHED;
        return new DiffEntry(kind, site.methodKey(), "ambiguous correspondence", oldSite, newSite);
    }

    public static void printReport(DiffReport r) {
        System.out.println("============================================================");
        System.out.printf("Patch Verification Diff : %s -> %s%n", r.oldJarName(), r.newJarName());
        System.out.println("============================================================");

        for (DiffEntry e : r.fixed()) {
            System.out.printf("[FIXED] %s (%s)%n", e.methodKey(), e.reason());
            System.out.printf("  old : line %d | %s (%s)%n",
                    e.oldSite().line(), e.oldSite().expr(), e.oldSite().sinkKind());
            SiteRecord n = e.newSite();
            System.out.printf("  new : line %d | %s (%s)%n", n.line(), n.expr(), n.sinkKind());
            if (!n.guards().isEmpty()) {
                System.out.printf("  guards  : %s%n", String.join(" && ", n.guards()));
            }
        }

        for (DiffEntry e : r.incompletePatches()) {
            SiteRecord n = e.newSite();
            System.out.printf("[INCOMPLETE_PATCH] [%s] %s (%s)%n",
                    n.tier(), e.methodKey(), e.reason());
            System.out.printf("  site    : line %d -> %d | %s (%s)%n",
                    e.oldSite().line(), n.line(), n.expr(), n.sinkKind());
            if (!n.guards().isEmpty()) {
                System.out.printf("  guards  : %s%n", String.join(" && ", n.guards()));
            }
            if (!n.witness().isEmpty()) {
                System.out.printf("  witness : %s%n", n.witness());
            }
        }

        for (DiffEntry e : r.introduced()) {
            SiteRecord n = e.newSite();
            System.out.printf("[INTRODUCED] [%s] %s (%s)%n",
                    n.tier(), e.methodKey(), e.reason());
            System.out.printf("  site    : line %d | %s (%s)%n",
                    n.line(), n.expr(), n.sinkKind());
            if (!n.witness().isEmpty()) {
                System.out.printf("  witness : %s%n", n.witness());
            }
        }

        for (DiffEntry e : r.unresolved()) {
            System.out.printf("[%s] %s (%s)%n", e.kind(), e.methodKey(), e.reason());
            if (e.oldSite() != null) {
                System.out.printf("  old : line %d | %s | %s%n", e.oldSite().line(), e.oldSite().expr(), e.oldSite().outcome());
            }
            if (e.newSite() != null) {
                System.out.printf("  new : line %d | %s | %s%n", e.newSite().line(), e.newSite().expr(), e.newSite().outcome());
            }
        }

        System.out.println("------------------------------------------------------------");
        System.out.printf("Diff Summary     : %d FIXED | %d INCOMPLETE_PATCH | %d INTRODUCED | %d unchanged alerts",
                r.fixed().size(), r.incompletePatches().size(), r.introduced().size(), r.unchangedAlerts());
        for (DiffKind kind : List.of(DiffKind.REMOVED, DiffKind.UNMATCHED, DiffKind.UNKNOWN)) {
            long count = r.unresolved().stream().filter(e -> e.kind() == kind).count();
            if (count > 0) System.out.printf(" | %d %s", count, kind);
        }
        System.out.println();
        System.out.println("------------------------------------------------------------");
    }

    private static Map<String, List<SiteRecord>> groupByBucket(List<SiteRecord> sites) {
        Map<String, List<SiteRecord>> map = new LinkedHashMap<>();
        for (SiteRecord s : sites) {
            // The IR expression includes the operator, operand names and literals.
            String key = s.sinkKind() + "|" + s.expr();
            map.computeIfAbsent(key, k -> new ArrayList<>()).add(s);
        }
        return map;
    }
}
