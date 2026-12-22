package soc;

import pascal.taie.World;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.ArithmeticExp;
import pascal.taie.ir.exp.ArrayLengthExp;
import pascal.taie.ir.exp.BinaryExp;
import pascal.taie.ir.exp.ConditionExp;
import pascal.taie.ir.exp.Exp;
import pascal.taie.ir.exp.FieldAccess;
import pascal.taie.ir.exp.InstanceFieldAccess;
import pascal.taie.ir.exp.IntLiteral;
import pascal.taie.ir.exp.InvokeExp;
import pascal.taie.ir.exp.NegExp;
import pascal.taie.ir.exp.NewArray;
import pascal.taie.ir.exp.NewMultiArray;
import pascal.taie.ir.exp.ShiftExp;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.proginfo.MethodRef;
import pascal.taie.ir.stmt.AssignStmt;
import pascal.taie.ir.stmt.Binary;
import pascal.taie.ir.stmt.Cast;
import pascal.taie.ir.stmt.Copy;
import pascal.taie.ir.stmt.If;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.LoadField;
import pascal.taie.ir.stmt.New;
import pascal.taie.ir.stmt.Return;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.ir.stmt.Unary;
import pascal.taie.language.classes.ClassHierarchy;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.classes.Modifier;
import pascal.taie.language.type.IntType;
import pascal.taie.language.type.Type;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Module 1: Lightweight interprocedural summaries (alwaysThrows, sinkParams,
 * 1-level return intervals) and candidate arithmetic sink discovery.
 */
public final class Summaries {

    public enum Tier { HIGH, ADVISORY }

    public record Candidate(
            JMethod method,
            AssignStmt<Var, ?> stmt,
            Stmt sinkStmt,
            String sinkKind,
            Tier tier
    ) {
        public boolean atOperation() {
            return sinkStmt == stmt;
        }
    }

    private record SinkInfo(Stmt stmt, String label) {}

    private final boolean allArithmetic;

    public final Set<JMethod> alwaysThrows = new HashSet<>();
    public final Map<JMethod, BitSet> sinkParams = new HashMap<>();
    public final Map<JMethod, BitSet> retDependsOnParams = new HashMap<>();
    public final Map<JMethod, Interval> returnIntervals = new HashMap<>();
    public final Map<JMethod, IR> methodIRs = new LinkedHashMap<>();
    public final Map<JMethod, MethodCFG> cfgs = new LinkedHashMap<>();

    public Summaries(List<JClass> targetClasses, List<JClass> allLoadedClasses) {
        this(targetClasses, allLoadedClasses, false);
    }

    public Summaries(List<JClass> targetClasses, List<JClass> allLoadedClasses, boolean allArithmetic) {
        this.allArithmetic = allArithmetic;
        Map<JMethod, IR> allIRs = new LinkedHashMap<>();
        for (JClass cls : allLoadedClasses) {
            for (JMethod m : cls.getDeclaredMethods()) {
                if (!m.isAbstract() && !m.isNative()) {
                    allIRs.put(m, m.getIR());
                }
            }
        }
        for (JClass cls : targetClasses) {
            for (JMethod m : cls.getDeclaredMethods()) {
                if (!m.isAbstract() && !m.isNative()) {
                    IR ir = allIRs.computeIfAbsent(m, JMethod::getIR);
                    methodIRs.put(m, ir);
                }
            }
        }
        computeAlwaysThrows(allIRs);
        for (Map.Entry<JMethod, IR> e : methodIRs.entrySet()) {
            cfgs.put(e.getKey(), new MethodCFG(e.getValue(), alwaysThrows));
        }
        if (!allArithmetic) {
            computeRetDependsOnParams();
            computeSinkParams();
        }
    }

    private void computeAlwaysThrows(Map<JMethod, IR> irMap) {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Map.Entry<JMethod, IR> e : irMap.entrySet()) {
                JMethod m = e.getKey();
                if (alwaysThrows.contains(m)) {
                    continue;
                }
                MethodCFG cfg = new MethodCFG(e.getValue(), alwaysThrows);
                if (!cfg.hasReachableReturn()) {
                    alwaysThrows.add(m);
                    changed = true;
                }
            }
        }
    }

    private void computeRetDependsOnParams() {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Map.Entry<JMethod, IR> e : methodIRs.entrySet()) {
                JMethod m = e.getKey();
                if (!(m.getReturnType() instanceof IntType)) {
                    continue;
                }
                IR ir = e.getValue();
                Set<Var> retFlow = new HashSet<>();
                for (Stmt s : ir.getStmts()) {
                    if (s instanceof Return r && r.getValue() != null) {
                        retFlow.add(r.getValue());
                    }
                }
                propagateBackward(ir, retFlow);
                BitSet deps = retDependsOnParams.computeIfAbsent(m, k -> new BitSet());
                List<Var> params = ir.getParams();
                for (int i = 0; i < params.size(); i++) {
                    if (retFlow.contains(params.get(i)) && !deps.get(i)) {
                        deps.set(i);
                        changed = true;
                    }
                }
            }
        }
    }

    private void computeSinkParams() {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Map.Entry<JMethod, IR> e : methodIRs.entrySet()) {
                JMethod m = e.getKey();
                IR ir = e.getValue();
                Set<Var> sizingVars = new HashSet<>();
                seedSizingVars(ir, sizingVars, null);
                propagateBackward(ir, sizingVars);

                BitSet sp = sinkParams.computeIfAbsent(m, k -> new BitSet());
                List<Var> params = ir.getParams();
                for (int i = 0; i < params.size(); i++) {
                    if (sizingVars.contains(params.get(i)) && !sp.get(i)) {
                        sp.set(i);
                        changed = true;
                    }
                }
            }
        }
    }

    /**
     * Collects variables flowing into allocation / sizing sinks within `ir`.
     * Keep every use so that a guard on one path cannot discharge another path.
     */
    private void seedSizingVars(IR ir, Set<Var> sizingVars, Map<Var, Set<SinkInfo>> sinks) {
        for (Stmt s : ir.getStmts()) {
            if (s instanceof New n) {
                Exp r = n.getRValue();
                if (r instanceof NewArray na) {
                    markSink(na.getLength(), s, "NewArray", sizingVars, sinks);
                } else if (r instanceof NewMultiArray nma) {
                    for (Var len : nma.getLengths()) {
                        markSink(len, s, "NewMultiArray", sizingVars, sinks);
                    }
                }
            } else if (s instanceof Invoke inv && !inv.isDynamic()) {
                InvokeExp ie = inv.getInvokeExp();
                MethodRef ref = ie.getMethodRef();
                String cls = ref.getDeclaringClass().getName();
                String name = ref.getName();
                int argc = ie.getArgCount();

                // Standard JDK allocation / sizing APIs
                if ((cls.equals("java.nio.ByteBuffer") || cls.equals("java.nio.CharBuffer")
                        || cls.equals("java.nio.IntBuffer") || cls.equals("java.nio.LongBuffer"))
                        && (name.equals("allocate") || name.equals("allocateDirect")) && argc >= 1) {
                    markSink(ie.getArg(0), s, cls.substring(cls.lastIndexOf('.') + 1) + "." + name, sizingVars, sinks);
                } else if (cls.equals("java.util.Arrays") && name.equals("copyOf") && argc >= 2) {
                    markSink(ie.getArg(1), s, "Arrays.copyOf", sizingVars, sinks);
                } else if (cls.equals("java.util.Arrays") && name.equals("copyOfRange") && argc >= 3) {
                    markSink(ie.getArg(1), s, "Arrays.copyOfRange", sizingVars, sinks);
                    markSink(ie.getArg(2), s, "Arrays.copyOfRange", sizingVars, sinks);
                } else if (cls.equals("java.lang.System") && name.equals("arraycopy") && argc >= 5) {
                    markSink(ie.getArg(4), s, "System.arraycopy", sizingVars, sinks);
                }

                // Intra-JAR sinkParams summary (CHA-resolved for polymorphic calls)
                for (JMethod callee : resolveTargets(inv)) {
                    BitSet sp = sinkParams.get(callee);
                    if (sp != null) {
                        for (int i = sp.nextSetBit(0); i >= 0; i = sp.nextSetBit(i + 1)) {
                            if (i < argc) {
                                markSink(ie.getArg(i), s, "sinkParam:" + callee.getName(), sizingVars, sinks);
                            }
                        }
                    }
                }
            }
        }
    }

    private static void markSink(Var v, Stmt sinkStmt, String label, Set<Var> set, Map<Var, Set<SinkInfo>> sinks) {
        set.add(v);
        if (sinks != null) {
            sinks.computeIfAbsent(v, k -> new LinkedHashSet<>()).add(new SinkInfo(sinkStmt, label));
        }
    }

    private void propagateBackward(IR ir, Set<Var> vars) {
        propagateBackward(ir, vars, null);
    }

    private void propagateBackward(IR ir, Set<Var> vars, Map<Var, Set<SinkInfo>> sinks) {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Stmt s : ir.getStmts()) {
                if (s instanceof Copy c && vars.contains(c.getLValue())) {
                    changed |= propagateUses(c.getLValue(), c.getRValue(), vars, sinks);
                } else if (s instanceof Cast c && vars.contains(c.getLValue())) {
                    changed |= propagateUses(c.getLValue(), c.getRValue().getValue(), vars, sinks);
                } else if (s instanceof Unary u && vars.contains(u.getLValue())) {
                    changed |= propagateUses(u.getLValue(), u.getRValue().getOperand(), vars, sinks);
                } else if (s instanceof Binary b && vars.contains(b.getLValue())) {
                    changed |= propagateUses(b.getLValue(), b.getRValue().getOperand1(), vars, sinks);
                    changed |= propagateUses(b.getLValue(), b.getRValue().getOperand2(), vars, sinks);
                } else if (s instanceof Invoke inv && !inv.isDynamic()
                        && inv.getResult() != null && vars.contains(inv.getResult())) {
                    InvokeExp ie = inv.getInvokeExp();
                    MethodRef ref = ie.getMethodRef();
                    Set<JMethod> targets = resolveTargets(inv);
                    boolean anyUnmodeled = targets.isEmpty();
                    for (JMethod callee : targets) {
                        BitSet deps = retDependsOnParams.get(callee);
                        if (deps != null && !deps.isEmpty()) {
                            for (int i = deps.nextSetBit(0); i >= 0; i = deps.nextSetBit(i + 1)) {
                                if (i < ie.getArgCount()) {
                                    changed |= propagateUses(inv.getResult(), ie.getArg(i), vars, sinks);
                                }
                            }
                        } else if (!methodIRs.containsKey(callee)) {
                            // External methods can resolve without a return-dependency summary.
                            // An in-target summary may still be empty during the fixpoint.
                            anyUnmodeled = true;
                        }
                    }
                    if (anyUnmodeled && ref.getReturnType() instanceof IntType) {
                        // Unmodeled/interface/native int->int sizing helper (e.g., SnappyApi.maxCompressedLength)
                        List<Type> ptypes = ref.getParameterTypes();
                        for (int i = 0; i < ie.getArgCount() && i < ptypes.size(); i++) {
                            if (ptypes.get(i) instanceof IntType) {
                                changed |= propagateUses(inv.getResult(), ie.getArg(i), vars, sinks);
                            }
                        }
                    }
                }
            }
        }
    }

    private static boolean propagateUses(Var from, Var to, Set<Var> vars, Map<Var, Set<SinkInfo>> sinks) {
        boolean added = vars.add(to);
        if (sinks == null) return added;
        return sinks.computeIfAbsent(to, k -> new LinkedHashSet<>()).addAll(sinks.get(from));
    }

    /**
     * Resolves all possible concrete target methods of `inv` using Class Hierarchy Analysis (CHA).
     * Returns an empty set for dynamic calls or unresolved/unimplemented targets.
     */
    public static Set<JMethod> resolveTargets(Invoke inv) {
        if (inv.isDynamic()) {
            return Set.of();
        }
        MethodRef ref = inv.getMethodRef();
        if (inv.isStatic() || inv.isSpecial()) {
            JMethod m = ref.resolveNullable();
            return m != null ? Set.of(m) : Set.of();
        }
        JClass decl = ref.getDeclaringClass();
        if (inv.isVirtual()) {
            JMethod m = ref.resolveNullable();
            if (m != null && (m.isPrivate() || m.isStatic()
                    || m.getModifiers().contains(Modifier.FINAL) || decl.isFinal())) {
                return Set.of(m);
            }
        }
        ClassHierarchy cha = World.get().getClassHierarchy();
        Set<JClass> concreteClasses = new LinkedHashSet<>();
        if (decl.isInterface()) {
            Deque<JClass> work = new ArrayDeque<>();
            Set<JClass> visitedIfaces = new HashSet<>();
            work.add(decl);
            visitedIfaces.add(decl);
            while (!work.isEmpty()) {
                JClass iface = work.poll();
                for (JClass subIface : cha.getDirectSubinterfacesOf(iface)) {
                    if (visitedIfaces.add(subIface)) {
                        work.add(subIface);
                    }
                }
                for (JClass impl : cha.getDirectImplementorsOf(iface)) {
                    for (JClass sub : cha.getAllSubclassesOf(impl)) {
                        if (!sub.isInterface() && !sub.isAbstract()) {
                            concreteClasses.add(sub);
                        }
                    }
                }
            }
        } else {
            for (JClass sub : cha.getAllSubclassesOf(decl)) {
                if (!sub.isInterface() && !sub.isAbstract()) {
                    concreteClasses.add(sub);
                }
            }
        }
        Set<JMethod> targets = new LinkedHashSet<>();
        for (JClass c : concreteClasses) {
            JMethod dispatched = cha.dispatch(c, ref);
            if (dispatched != null) {
                targets.add(dispatched);
            }
        }
        return targets;
    }

    private Map<Var, Set<SinkInfo>> discoverSinks(IR ir, MethodCFG cfg) {
        // Map each Var to a canonical quantity key for wraparound-guard matching
        // (same ArrayLengthExp base or same LoadField base+field)
        Map<Var, String> quantityKey = new HashMap<>();
        Map<Var, Binary> binDefs = new HashMap<>();
        Map<Var, Integer> defCounts = new HashMap<>();
        for (Stmt s : ir.getStmts()) {
            s.getDef().ifPresent(lv -> {
                if (lv instanceof Var v) {
                    defCounts.merge(v, 1, Integer::sum);
                }
            });
            if (s instanceof Unary u && u.getRValue() instanceof ArrayLengthExp ale) {
                quantityKey.put(u.getLValue(), "len:" + cfg.varIndex(ale.getBase()));
            } else if (s instanceof LoadField lf) {
                FieldAccess fa = lf.getFieldAccess();
                String baseId = (fa instanceof InstanceFieldAccess ifa) ? String.valueOf(cfg.varIndex(ifa.getBase())) : "static";
                quantityKey.put(lf.getLValue(), "fld:" + baseId + ":" + lf.getFieldRef());
            } else if (s instanceof Binary b) {
                binDefs.put(b.getLValue(), b);
            }
        }

        // Trace nested expressions for sizing and bounds uses in the same backwards pass.
        Set<Var> vars = new HashSet<>();
        Map<Var, Set<SinkInfo>> sinks = new HashMap<>();
        seedSizingVars(ir, vars, sinks);
        for (int i = 0; i < cfg.size; i++) {
            if (!cfg.reachable[i]) continue;
            if (cfg.stmts.get(i) instanceof If ifs) {
                ConditionExp cond = ifs.getCondition();
                ConditionExp.Op op = cond.getOperator();
                if (op != ConditionExp.Op.LT && op != ConditionExp.Op.LE
                        && op != ConditionExp.Op.GT && op != ConditionExp.Op.GE) {
                    continue;
                }
                Var op1 = cond.getOperand1();
                Var op2 = cond.getOperand2();
                if (!isWraparoundGuard(op1, op2, binDefs, defCounts, quantityKey)) {
                    markSink(op1, ifs, "BoundsCheck", vars, sinks);
                    markSink(op2, ifs, "BoundsCheck", vars, sinks);
                }
            }
        }
        propagateBackward(ir, vars, sinks);
        return sinks;
    }

    public List<Candidate> discoverCandidates(JMethod m) {
        IR ir = methodIRs.get(m);
        MethodCFG cfg = cfgs.get(m);
        if (ir == null || cfg == null) {
            return List.of();
        }

        Map<Var, Set<SinkInfo>> sinks = allArithmetic ? Map.of() : discoverSinks(ir, cfg);
        List<Candidate> result = new ArrayList<>();
        for (int i = 0; i < cfg.size; i++) {
            if (!cfg.reachable[i]) continue;
            Stmt stmt = cfg.stmts.get(i);
            AssignStmt<Var, ?> op;
            Tier tier;
            if (stmt instanceof Binary bin && isTargetOverflowOp(bin)) {
                op = bin;
                tier = classifyTier(bin);
            } else if (stmt instanceof Unary u && u.getRValue() instanceof NegExp neg
                    && IntervalAnalysis.isIntLike(neg.getType())) {
                op = u;
                tier = Tier.HIGH;
            } else {
                continue;
            }
            if (allArithmetic) {
                // Anchor guards at the operation itself. Later checks cannot prevent its execution.
                result.add(new Candidate(m, op, op, "Arithmetic", tier));
                continue;
            }
            for (SinkInfo sink : sinks.getOrDefault(op.getLValue(), Set.of())) {
                if (cfg.reachable[sink.stmt().getIndex()]) {
                    result.add(new Candidate(m, op, sink.stmt(), sink.label(), tier));
                }
            }
        }
        return result;
    }

    public static boolean isTargetOverflowOp(Binary bin) {
        BinaryExp exp = bin.getRValue();
        if (!IntervalAnalysis.isIntLike(exp.getType())) {
            return false;
        }
        if (exp instanceof ArithmeticExp ae) {
            return ae.getOperator() != ArithmeticExp.Op.REM;
        }
        if (exp instanceof ShiftExp se) {
            return se.getOperator() == ShiftExp.Op.SHL;
        }
        return false;
    }

    /**
     * Detects wraparound-guard idioms as candidate-sink exclusions ONLY:
     * e.g., `s < a`, `s >= a`, `s < b`, `s >= b`, `s < 0`, `s >= 0`
     * where `s` is defined as `a + b`, `a * k`, or `a << k`
     * (including when `a` and the compared var are both `arr.length` for the same array).
     */
    private static boolean isWraparoundGuard(
            Var v1, Var v2,
            Map<Var, Binary> binDefs,
            Map<Var, Integer> defCounts,
            Map<Var, String> quantityKey
    ) {
        return isWrapGuardPair(v1, v2, binDefs, defCounts, quantityKey)
                || isWrapGuardPair(v2, v1, binDefs, defCounts, quantityKey);
    }

    private static boolean isWrapGuardPair(
            Var s, Var other,
            Map<Var, Binary> binDefs,
            Map<Var, Integer> defCounts,
            Map<Var, String> quantityKey
    ) {
        Binary def = binDefs.get(s);
        if (def == null || defCounts.getOrDefault(s, 0) != 1 || !isTargetOverflowOp(def)) {
            return false;
        }
        // A sign test on a difference or quotient can itself be a bounds check.
        if (def.getRValue() instanceof ArithmeticExp ae
                && ae.getOperator() != ArithmeticExp.Op.ADD && ae.getOperator() != ArithmeticExp.Op.MUL) {
            return false;
        }
        // Comparison against constant 0 (e.g., `if (s < 0) throw`)
        if (other.isConst() && other.getConstValue() instanceof IntLiteral il && il.getValue() == 0) {
            return true;
        }
        Var a = def.getRValue().getOperand1();
        Var b = def.getRValue().getOperand2();
        return sameQuantity(other, a, quantityKey) || sameQuantity(other, b, quantityKey);
    }

    private static boolean sameQuantity(Var x, Var y, Map<Var, String> quantityKey) {
        if (x.equals(y)) return true;
        String kx = quantityKey.get(x);
        String ky = quantityKey.get(y);
        return kx != null && kx.equals(ky);
    }

    private static Tier classifyTier(Binary bin) {
        BinaryExp exp = bin.getRValue();
        Var op1 = exp.getOperand1();
        Var op2 = exp.getOperand2();
        boolean c1 = op1.isConst();
        boolean c2 = op2.isConst();

        if (exp instanceof ArithmeticExp ae && ae.getOperator() == ArithmeticExp.Op.DIV) {
            return Tier.HIGH;
        }
        if (exp instanceof ArithmeticExp ae && ae.getOperator() == ArithmeticExp.Op.MUL) {
            if (!c1 && !c2) return Tier.HIGH;
            int k = c1 ? intConst(op1) : intConst(op2);
            return k != 0 && k != 1 ? Tier.HIGH : Tier.ADVISORY;
        }
        if (exp instanceof ShiftExp se && se.getOperator() == ShiftExp.Op.SHL) {
            if (!c2) return Tier.HIGH;
            return (intConst(op2) & 31) >= 1 ? Tier.HIGH : Tier.ADVISORY;
        }
        // ADD and SUB with a constant include Java's increment and decrement.
        return (!c1 && !c2) ? Tier.HIGH : Tier.ADVISORY;
    }

    private static int intConst(Var v) {
        return (v.isConst() && v.getConstValue() instanceof IntLiteral il) ? il.getValue() : 0;
    }
}
