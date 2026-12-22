package soc;

import pascal.taie.ir.exp.ArithmeticExp;
import pascal.taie.ir.exp.ArrayLengthExp;
import pascal.taie.ir.exp.BinaryExp;
import pascal.taie.ir.exp.BitwiseExp;
import pascal.taie.ir.exp.CastExp;
import pascal.taie.ir.exp.ConditionExp;
import pascal.taie.ir.exp.IntLiteral;
import pascal.taie.ir.exp.Literal;
import pascal.taie.ir.exp.NegExp;
import pascal.taie.ir.exp.ShiftExp;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.AssignLiteral;
import pascal.taie.ir.stmt.AssignStmt;
import pascal.taie.ir.stmt.Binary;
import pascal.taie.ir.stmt.Cast;
import pascal.taie.ir.stmt.Copy;
import pascal.taie.ir.stmt.If;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.LoadArray;
import pascal.taie.ir.stmt.LoadField;
import pascal.taie.ir.stmt.Return;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.ir.stmt.Unary;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.BooleanType;
import pascal.taie.language.type.ByteType;
import pascal.taie.language.type.CharType;
import pascal.taie.language.type.IntType;
import pascal.taie.language.type.ShortType;
import pascal.taie.language.type.Type;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Module 2: Stage 1 Intraprocedural Interval Abstract Interpretation with
 * sound Java primitive seeding, branch-condition refinement, dead-edge pruning,
 * widening at loop headers, narrowing, and 1-level callee return summaries.
 */
public final class IntervalAnalysis {

    private static final int WIDEN_THRESHOLD = 3;
    private static final int NARROW_PASSES = 2;
    private static final int MAX_SUMMARY_PASSES = 8;

    public static final class Result {
        public final MethodCFG cfg;
        public final Interval[][] inState; // [stmtIdx][varIdx], null means unreachable

        Result(MethodCFG cfg, Interval[][] inState) {
            this.cfg = cfg;
            this.inState = inState;
        }

        public Interval getIntervalBefore(int stmtIdx, Var v) {
            if (inState[stmtIdx] == null) {
                return Interval.BOT;
            }
            return evalVar(cfg, inState[stmtIdx], v);
        }

        /**
         * Computes the candidate's mathematical range before 32-bit wrap.
         */
        public Interval evalCandidateExact(AssignStmt<Var, ?> stmt) {
            Interval[] st = inState[stmt.getIndex()];
            if (st == null) {
                return Interval.BOT;
            }
            if (stmt.getRValue() instanceof NegExp neg) {
                return evalVar(cfg, st, neg.getOperand()).neg();
            }
            BinaryExp exp = (BinaryExp) stmt.getRValue();
            Interval a = evalVar(cfg, st, exp.getOperand1());
            Interval b = evalVar(cfg, st, exp.getOperand2());
            if (exp instanceof ArithmeticExp ae) {
                Interval range = arithmetic(ae.getOperator(), a, b);
                if (ae.getOperator() == ArithmeticExp.Op.DIV && !range.fitsInt32()
                        && !canReachDivisionOverflow(stmt.getIndex(), ae)) {
                    return range.meet(Interval.INT_RANGE);
                }
                return range;
            }
            if (exp instanceof ShiftExp se && se.getOperator() == ShiftExp.Op.SHL) {
                return a.shlExact(b);
            }
            return Interval.TOP;
        }

        // The unique overflow pair can be lost at a join, e.g. after a short-circuit guard.
        // Walk backward with both operands fixed until a definition invalidates that assumption.
        private boolean canReachDivisionOverflow(int site, ArithmeticExp div) {
            Var x = div.getOperand1(), y = div.getOperand2();
            if (x == y) return false;
            int xi = cfg.varIndex(x), yi = cfg.varIndex(y);
            boolean[] seen = new boolean[cfg.size];
            Deque<Integer> work = new ArrayDeque<>();
            work.add(site);
            seen[site] = true;
            while (!work.isEmpty()) {
                int node = work.remove();
                if (node == 0) return true;
                for (int p : cfg.preds[node]) {
                    if (seen[p] || inState[p] == null) continue;
                    Stmt pred = cfg.stmts.get(p);
                    var def = pred.getDef().orElse(null);
                    if (def == x || def == y) return true;
                    if (pred instanceof If branch && cfg.ifTrueTarget[p] != cfg.ifFalseTarget[p]) {
                        Interval[] state = inState[p].clone();
                        state[xi] = state[xi].meet(Interval.of(Integer.MIN_VALUE));
                        state[yi] = state[yi].meet(Interval.of(-1));
                        if (state[xi].isBottom || state[yi].isBottom
                                || refineBranch(cfg, state, branch.getCondition(), cfg.ifTrueTarget[p] == node) == null) {
                            continue;
                        }
                    }
                    seen[p] = true;
                    work.add(p);
                }
            }
            return false;
        }
    }

    /**
     * Computes return-interval summaries for intra-JAR int-returning methods via
     * sound descending fixpoint iteration from INT_RANGE (top), bounded by MAX_SUMMARY_PASSES.
     * Every intermediate iterate is a sound over-approximation of concrete return values.
     */
    public static void computeReturnSummaries(Summaries summaries) {
        Map<JMethod, Interval> prev = new HashMap<>();
        for (int pass = 0; pass < MAX_SUMMARY_PASSES; pass++) {
            Map<JMethod, Interval> next = new HashMap<>();
            for (Map.Entry<JMethod, MethodCFG> e : summaries.cfgs.entrySet()) {
                JMethod m = e.getKey();
                if (!(m.getReturnType() instanceof IntType)) {
                    continue;
                }
                MethodCFG cfg = e.getValue();
                if (cfg.size == 0 || cfg.size > 500) {
                    continue;
                }
                Result r = analyze(cfg, prev);
                Interval ret = Interval.BOT;
                for (int i = 0; i < cfg.size; i++) {
                    if (r.inState[i] != null && cfg.stmts.get(i) instanceof Return retStmt && retStmt.getValue() != null) {
                        ret = ret.join(evalVar(cfg, r.inState[i], retStmt.getValue()));
                    }
                }
                if (!ret.isBottom) {
                    Interval wrapped = ret.wrapToInt32();
                    if (!wrapped.equals(Interval.INT_RANGE) && !wrapped.equals(Interval.TOP)) {
                        next.put(m, wrapped);
                    }
                }
            }
            if (next.equals(prev)) {
                prev = next;
                break;
            }
            prev = next;
        }
        summaries.returnIntervals.clear();
        summaries.returnIntervals.putAll(prev);
    }

    public static Result analyze(MethodCFG cfg, Map<JMethod, Interval> returnSummaries) {
        int n = cfg.size;
        int numVars = cfg.numVars;
        Interval[][] inState = new Interval[n][];
        if (n == 0) {
            return new Result(cfg, inState);
        }

        // Seed entry state using Java primitive types
        Interval[] entry = new Interval[numVars];
        for (int i = 0; i < numVars; i++) {
            entry[i] = seedForType(cfg.allVars.get(i));
        }
        inState[0] = entry;

        int[] visits = new int[n];
        Deque<Integer> work = new ArrayDeque<>();
        boolean[] inWork = new boolean[n];
        work.add(0);
        inWork[0] = true;

        // Phase 1: Ascending fixpoint with widening at loop headers
        while (!work.isEmpty()) {
            int u = work.poll();
            inWork[u] = false;
            Interval[] st = inState[u];
            if (st == null) continue;
            visits[u]++;

            Stmt stmt = cfg.stmts.get(u);
            if (stmt instanceof If ifs) {
                Interval[] trueSt = refineBranch(cfg, st, ifs.getCondition(), true);
                Interval[] falseSt = refineBranch(cfg, st, ifs.getCondition(), false);
                if (cfg.ifTrueTarget[u] >= 0 && trueSt != null) {
                    propagate(cfg, u, cfg.ifTrueTarget[u], trueSt, inState, visits, work, inWork, false);
                }
                if (cfg.ifFalseTarget[u] >= 0 && falseSt != null) {
                    propagate(cfg, u, cfg.ifFalseTarget[u], falseSt, inState, visits, work, inWork, false);
                }
            } else {
                Interval[] out = transfer(cfg, st, stmt, returnSummaries);
                for (int v : cfg.normalSuccs[u]) {
                    propagate(cfg, u, v, out, inState, visits, work, inWork, false);
                }
                // Exception aborts stmt before writing its LHS, so propagate pre-state `st`
                for (int v : cfg.excSuccs[u]) {
                    propagate(cfg, u, v, st, inState, visits, work, inWork, false);
                }
            }
        }

        // Phase 2: Narrowing passes to recover loop-bound intervals
        for (int pass = 0; pass < NARROW_PASSES; pass++) {
            Interval[][] nextIn = new Interval[n][];
            nextIn[0] = entry;
            for (int u = 0; u < n; u++) {
                Interval[] st = inState[u];
                if (st == null) continue;
                Stmt stmt = cfg.stmts.get(u);
                if (stmt instanceof If ifs) {
                    Interval[] trueSt = refineBranch(cfg, st, ifs.getCondition(), true);
                    Interval[] falseSt = refineBranch(cfg, st, ifs.getCondition(), false);
                    if (cfg.ifTrueTarget[u] >= 0 && trueSt != null) {
                        mergeNarrow(nextIn, cfg.ifTrueTarget[u], trueSt);
                    }
                    if (cfg.ifFalseTarget[u] >= 0 && falseSt != null) {
                        mergeNarrow(nextIn, cfg.ifFalseTarget[u], falseSt);
                    }
                } else {
                    Interval[] out = transfer(cfg, st, stmt, returnSummaries);
                    for (int v : cfg.normalSuccs[u]) {
                        mergeNarrow(nextIn, v, out);
                    }
                    for (int v : cfg.excSuccs[u]) {
                        mergeNarrow(nextIn, v, st);
                    }
                }
            }
            for (int i = 1; i < n; i++) {
                if (inState[i] != null && nextIn[i] != null) {
                    inState[i] = narrowStates(inState[i], nextIn[i]);
                }
            }
        }

        return new Result(cfg, inState);
    }

    private static void propagate(
            MethodCFG cfg, int u, int v, Interval[] edgeState,
            Interval[][] inState, int[] visits, Deque<Integer> work, boolean[] inWork, boolean narrow
    ) {
        Interval[] old = inState[v];
        Interval[] merged;
        if (old == null) {
            merged = edgeState.clone();
        } else if (cfg.isLoopHeader[v] && cfg.isBackEdge(u, v) && visits[v] >= WIDEN_THRESHOLD) {
            merged = widenStates(old, joinStates(old, edgeState));
        } else {
            merged = joinStates(old, edgeState);
        }
        if (old == null || !Arrays.equals(old, merged)) {
            inState[v] = merged;
            if (!inWork[v]) {
                work.add(v);
                inWork[v] = true;
            }
        }
    }

    private static void mergeNarrow(Interval[][] nextIn, int v, Interval[] edgeState) {
        if (nextIn[v] == null) {
            nextIn[v] = edgeState.clone();
        } else {
            nextIn[v] = joinStates(nextIn[v], edgeState);
        }
    }

    private static Interval arithmetic(ArithmeticExp.Op op, Interval a, Interval b) {
        return switch (op) {
            case ADD -> a.add(b);
            case SUB -> a.sub(b);
            case MUL -> a.mul(b);
            case DIV -> a.meet(Interval.INT_RANGE).div(b.meet(Interval.INT_RANGE));
            case REM -> a.rem(b);
        };
    }

    private static Interval[] transfer(MethodCFG cfg, Interval[] in, Stmt stmt, Map<JMethod, Interval> returnSummaries) {
        Interval[] out = in.clone();
        if (stmt instanceof AssignLiteral al) {
            Var lv = al.getLValue();
            if (isIntLike(lv.getType())) {
                Literal lit = al.getRValue();
                if (lit instanceof IntLiteral il) {
                    out[cfg.varIndex(lv)] = Interval.of(il.getValue());
                }
            }
        } else if (stmt instanceof Copy c) {
            Var lv = c.getLValue();
            if (isIntLike(lv.getType())) {
                out[cfg.varIndex(lv)] = evalVar(cfg, in, c.getRValue());
            }
        } else if (stmt instanceof Cast c) {
            Var lv = c.getLValue();
            CastExp ce = c.getRValue();
            if (isIntLike(lv.getType())) {
                Interval src = evalVar(cfg, in, ce.getValue());
                Interval targetRange = rangeForType(ce.getCastType());
                out[cfg.varIndex(lv)] = fitsInside(src, targetRange) ? src : targetRange;
            }
        } else if (stmt instanceof Unary u) {
            Var lv = u.getLValue();
            if (u.getRValue() instanceof ArrayLengthExp) {
                out[cfg.varIndex(lv)] = Interval.NON_NEG_INT;
            } else if (u.getRValue() instanceof NegExp ne && isIntLike(lv.getType())) {
                out[cfg.varIndex(lv)] = evalVar(cfg, in, ne.getOperand()).neg().wrapToInt32();
            }
        } else if (stmt instanceof Binary b) {
            Var lv = b.getLValue();
            if (isIntLike(lv.getType())) {
                BinaryExp exp = b.getRValue();
                Interval a = evalVar(cfg, in, exp.getOperand1());
                Interval c = evalVar(cfg, in, exp.getOperand2());
                Interval res;
                if (exp instanceof ArithmeticExp ae) {
                    res = arithmetic(ae.getOperator(), a, c).wrapToInt32();
                } else if (exp instanceof ShiftExp se) {
                    res = switch (se.getOperator()) {
                        case SHL -> a.shlExact(c).wrapToInt32();
                        case SHR -> a.shr(c).wrapToInt32();
                        case USHR -> a.ushr(c).wrapToInt32();
                    };
                } else if (exp instanceof BitwiseExp be) {
                    res = switch (be.getOperator()) {
                        case AND -> a.bitwiseAnd(c);
                        case OR -> a.bitwiseOr(c);
                        case XOR -> a.bitwiseXor(c);
                    };
                } else {
                    res = rangeForType(lv.getType());
                }
                out[cfg.varIndex(lv)] = res;
            }
        } else if (stmt instanceof LoadField lf) {
            Var lv = lf.getLValue();
            if (isIntLike(lv.getType())) {
                out[cfg.varIndex(lv)] = rangeForType(lf.getFieldRef().getType());
            }
        } else if (stmt instanceof LoadArray la) {
            Var lv = la.getLValue();
            if (isIntLike(lv.getType())) {
                out[cfg.varIndex(lv)] = rangeForType(la.getRValue().getType());
            }
        } else if (stmt instanceof Invoke inv && inv.getResult() != null) {
            Var lv = inv.getResult();
            if (isIntLike(lv.getType())) {
                Interval ret = null;
                if (!inv.isDynamic()) {
                    Set<JMethod> targets = Summaries.resolveTargets(inv);
                    if (!targets.isEmpty()) {
                        Interval joined = Interval.BOT;
                        boolean allKnown = true;
                        for (JMethod callee : targets) {
                            Interval iv = returnSummaries.get(callee);
                            if (iv == null) {
                                allKnown = false;
                                break;
                            }
                            joined = joined.join(iv);
                        }
                        if (allKnown && !joined.isBottom) {
                            ret = joined;
                        }
                    }
                    if (ret == null) {
                        ret = knownJdkReturnInterval(inv);
                    }
                }
                out[cfg.varIndex(lv)] = (ret != null) ? ret : rangeForType(lv.getType());
            }
        }
        return out;
    }

    /**
     * Sound JDK return intervals for standard non-negative size/length methods.
     */
    private static Interval knownJdkReturnInterval(Invoke inv) {
        String cls = inv.getMethodRef().getDeclaringClass().getName();
        String name = inv.getMethodRef().getName();
        if (name.equals("length") && (cls.equals("java.lang.String")
                || cls.equals("java.lang.CharSequence") || cls.equals("java.lang.StringBuilder"))) {
            return Interval.NON_NEG_INT;
        }
        if ((name.equals("remaining") || name.equals("position") || name.equals("limit") || name.equals("capacity"))
                && cls.startsWith("java.nio.") && cls.endsWith("Buffer")) {
            return Interval.NON_NEG_INT;
        }
        if (name.equals("size") && (cls.startsWith("java.util."))) {
            return Interval.NON_NEG_INT;
        }
        return null;
    }

    /**
     * Refines intervals of operands along true or false branch of `cond`.
     * Returns null if the branch is provably infeasible.
     */
    private static Interval[] refineBranch(MethodCFG cfg, Interval[] in, ConditionExp cond, boolean takeTrue) {
        Var v1 = cond.getOperand1();
        Var v2 = cond.getOperand2();
        if (!isIntLike(v1.getType()) || !isIntLike(v2.getType())) {
            return in.clone();
        }
        ConditionExp.Op op = takeTrue ? cond.getOperator() : negate(cond.getOperator());
        Interval i1 = evalVar(cfg, in, v1);
        Interval i2 = evalVar(cfg, in, v2);
        if (i1.isBottom || i2.isBottom) {
            return null;
        }

        Interval r1 = i1;
        Interval r2 = i2;
        switch (op) {
            case EQ -> {
                Interval m = i1.meet(i2);
                r1 = m;
                r2 = m;
            }
            case NE -> {
                if (i1.isConst() && i2.isConst() && i1.lo.equals(i2.lo)) {
                    return null;
                }
                if (i2.isConst()) {
                    if (i1.lo != null && i1.lo.equals(i2.lo)) r1 = Interval.of(i1.lo.add(BigInteger.ONE), i1.hi);
                    if (i1.hi != null && i1.hi.equals(i2.lo)) r1 = Interval.of(i1.lo, i1.hi.subtract(BigInteger.ONE));
                }
                if (i1.isConst()) {
                    if (i2.lo != null && i2.lo.equals(i1.lo)) r2 = Interval.of(i2.lo.add(BigInteger.ONE), i2.hi);
                    if (i2.hi != null && i2.hi.equals(i1.lo)) r2 = Interval.of(i2.lo, i2.hi.subtract(BigInteger.ONE));
                }
            }
            case LT -> {
                if (i2.hi != null) r1 = r1.meet(Interval.of(null, i2.hi.subtract(BigInteger.ONE)));
                if (i1.lo != null) r2 = r2.meet(Interval.of(i1.lo.add(BigInteger.ONE), null));
            }
            case LE -> {
                if (i2.hi != null) r1 = r1.meet(Interval.of(null, i2.hi));
                if (i1.lo != null) r2 = r2.meet(Interval.of(i1.lo, null));
            }
            case GT -> {
                if (i2.lo != null) r1 = r1.meet(Interval.of(i2.lo.add(BigInteger.ONE), null));
                if (i1.hi != null) r2 = r2.meet(Interval.of(null, i1.hi.subtract(BigInteger.ONE)));
            }
            case GE -> {
                if (i2.lo != null) r1 = r1.meet(Interval.of(i2.lo, null));
                if (i1.hi != null) r2 = r2.meet(Interval.of(null, i1.hi));
            }
        }
        if (r1.isBottom || r2.isBottom) {
            return null;
        }
        Interval[] out = in.clone();
        if (!v1.isConst()) out[cfg.varIndex(v1)] = r1;
        if (!v2.isConst()) out[cfg.varIndex(v2)] = r2;
        return out;
    }

    public static ConditionExp.Op negate(ConditionExp.Op op) {
        return switch (op) {
            case EQ -> ConditionExp.Op.NE;
            case NE -> ConditionExp.Op.EQ;
            case LT -> ConditionExp.Op.GE;
            case GE -> ConditionExp.Op.LT;
            case LE -> ConditionExp.Op.GT;
            case GT -> ConditionExp.Op.LE;
        };
    }

    public static Interval evalVar(MethodCFG cfg, Interval[] st, Var v) {
        if (v.isConst() && v.getConstValue() instanceof IntLiteral il) {
            return Interval.of(il.getValue());
        }
        Interval iv = st[cfg.varIndex(v)];
        return iv != null ? iv : rangeForType(v.getType());
    }

    public static boolean isIntLike(Type t) {
        return t instanceof IntType || t instanceof ByteType || t instanceof ShortType
                || t instanceof CharType || t instanceof BooleanType;
    }

    public static Interval seedForType(Var v) {
        if (v.isConst() && v.getConstValue() instanceof IntLiteral il) {
            return Interval.of(il.getValue());
        }
        return rangeForType(v.getType());
    }

    public static Interval rangeForType(Type t) {
        if (t instanceof ByteType) return Interval.BYTE_RANGE;
        if (t instanceof ShortType) return Interval.SHORT_RANGE;
        if (t instanceof CharType) return Interval.CHAR_RANGE;
        if (t instanceof BooleanType) return Interval.BOOL_RANGE;
        if (t instanceof IntType) return Interval.INT_RANGE;
        return Interval.TOP;
    }

    private static boolean fitsInside(Interval sub, Interval sup) {
        if (sub.isBottom) return true;
        boolean loOk = sup.lo == null || (sub.lo != null && sub.lo.compareTo(sup.lo) >= 0);
        boolean hiOk = sup.hi == null || (sub.hi != null && sub.hi.compareTo(sup.hi) <= 0);
        return loOk && hiOk;
    }

    private static Interval[] joinStates(Interval[] a, Interval[] b) {
        Interval[] res = new Interval[a.length];
        for (int i = 0; i < a.length; i++) {
            res[i] = a[i].join(b[i]);
        }
        return res;
    }

    private static Interval[] widenStates(Interval[] oldSt, Interval[] newSt) {
        Interval[] res = new Interval[oldSt.length];
        for (int i = 0; i < oldSt.length; i++) {
            res[i] = oldSt[i].widen(newSt[i]);
        }
        return res;
    }

    private static Interval[] narrowStates(Interval[] oldSt, Interval[] newSt) {
        Interval[] res = new Interval[oldSt.length];
        for (int i = 0; i < oldSt.length; i++) {
            res[i] = oldSt[i].narrow(newSt[i]);
        }
        return res;
    }
}
