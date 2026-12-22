package soc;

import pascal.taie.ir.exp.ArithmeticExp;
import pascal.taie.ir.exp.ArrayLengthExp;
import pascal.taie.ir.exp.BinaryExp;
import pascal.taie.ir.exp.BitwiseExp;
import pascal.taie.ir.exp.CastExp;
import pascal.taie.ir.exp.ConditionExp;
import pascal.taie.ir.exp.FieldAccess;
import pascal.taie.ir.exp.InstanceFieldAccess;
import pascal.taie.ir.exp.IntLiteral;
import pascal.taie.ir.exp.NegExp;
import pascal.taie.ir.exp.ShiftExp;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.proginfo.FieldRef;
import pascal.taie.ir.stmt.AssignLiteral;
import pascal.taie.ir.stmt.Binary;
import pascal.taie.ir.stmt.Cast;
import pascal.taie.ir.stmt.Copy;
import pascal.taie.ir.stmt.If;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.LoadField;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.ir.stmt.StoreField;
import pascal.taie.ir.stmt.Unary;
import pascal.taie.language.type.ByteType;
import pascal.taie.language.type.CharType;
import pascal.taie.language.type.IntType;
import pascal.taie.language.type.ShortType;
import pascal.taie.language.type.Type;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Module 3: Stage 2 Dominator-Tree Guard Extraction + Acyclic Backward Def-Use
 * Slicing -> QF_BV SMT-LIB2 verification via `z3 -in`.
 */
public final class SmtVerifier implements AutoCloseable {

    public enum Status { SAT, UNSAT, UNKNOWN }

    public record VerificationResult(
            Status status,
            List<String> guards,
            Map<String, Integer> witness,
            Integer op1Val,
            Integer op2Val,
            Integer wrappedVal,
            String smtQuery
    ) {}

    private record Guard(int stmtIdx, ConditionExp cond, boolean takeTrue) {
        ConditionExp.Op effectiveOp() {
            return takeTrue ? cond.getOperator() : IntervalAnalysis.negate(cond.getOperator());
        }

        String describe() {
            return cond.getOperand1().getName() + " " + effectiveOp() + " " + cond.getOperand2().getName();
        }
    }

    private record FieldLoadRecord(int stmtIdx, String symbol) {}

    private static final int TIMEOUT_MS = 5000;
    private static final String END_MARKER = "__OD_END__";
    private static final Pattern VALUE_PAIR = Pattern.compile("\\(([^()\\s]+)\\s+#x([0-9a-fA-F]{8})\\)");

    private final String z3Path;
    private Process z3Proc;
    private BufferedWriter z3Writer;
    private BufferedReader z3Reader;

    public SmtVerifier(String z3Path) {
        this.z3Path = z3Path;
    }

    private void ensureZ3Started() throws IOException {
        if (z3Proc != null && z3Proc.isAlive()) {
            return;
        }
        z3Proc = new ProcessBuilder(z3Path, "-in")
                .redirectErrorStream(true)
                .start();
        z3Writer = new BufferedWriter(new OutputStreamWriter(z3Proc.getOutputStream(), StandardCharsets.UTF_8));
        z3Reader = new BufferedReader(new InputStreamReader(z3Proc.getInputStream(), StandardCharsets.UTF_8));
    }

    @Override
    public void close() throws IOException {
        if (z3Proc == null) {
            return;
        }
        try {
            if (z3Proc.isAlive()) {
                z3Writer.write("(exit)\n");
                z3Writer.flush();
            }
        } finally {
            z3Writer.close();
            z3Reader.close();
            z3Proc.destroy();
            z3Proc = null;
            z3Writer = null;
            z3Reader = null;
        }
    }

    public VerificationResult verify(Summaries.Candidate cand, IntervalAnalysis.Result stage1)
            throws IOException, InterruptedException {
        MethodCFG cfg = stage1.cfg;
        cfg.ensureReachingDefs();

        int candIdx = cand.stmt().getIndex();
        int guardAnchor = cand.sinkStmt().getIndex();
        List<Guard> guards = collectDominatingGuards(cfg, guardAnchor);

        SliceBuilder sb = new SliceBuilder(cfg, stage1);
        for (Guard g : guards) {
            sb.emitGuard(g);
        }

        var exp = cand.stmt().getRValue();
        List<String> querySymbols = new ArrayList<>();
        querySymbols.add("__op1");
        String wrappedExpr;
        if (exp instanceof NegExp neg) {
            sb.bindOperand("__op1", neg.getOperand(), candIdx);
            sb.asserts.add("(assert (= __op1 #x80000000))");
            wrappedExpr = "(bvneg __op1)";
        } else {
            BinaryExp bin = (BinaryExp) exp;
            sb.bindOperand("__op1", bin.getOperand1(), candIdx);
            sb.bindOperand("__op2", bin.getOperand2(), candIdx);
            querySymbols.add("__op2");
            wrappedExpr = sb.encodeBinary32(bin, "__op1", "__op2");
            if (bin.getOperator() == ArithmeticExp.Op.DIV) {
                // MIN_VALUE / -1 is the only overflowing Java integer division.
                sb.asserts.add("(assert (and (= __op1 #x80000000) (= __op2 #xffffffff)))");
            } else {
                String a = "((_ sign_extend 32) __op1)";
                String exact64 = bin instanceof ShiftExp
                        ? "(bvshl " + a + " ((_ zero_extend 32) (bvand __op2 #x0000001f)))"
                        : encodeArithmetic((ArithmeticExp) bin, a, "((_ sign_extend 32) __op2)");
                sb.decls.add("(declare-const __exact64 (_ BitVec 64))");
                sb.asserts.add("(assert (= __exact64 " + exact64 + "))");
                sb.asserts.add("(assert (or (bvslt __exact64 #xffffffff80000000) (bvsgt __exact64 #x000000007fffffff)))");
            }
        }
        sb.decls.add("(declare-const __wrapped (_ BitVec 32))");
        sb.asserts.add("(assert (= __wrapped " + wrappedExpr + "))");

        StringBuilder smt = new StringBuilder();
        smt.append("(set-logic QF_BV)\n");
        smt.append("(set-option :timeout ").append(TIMEOUT_MS).append(")\n");
        for (String d : sb.decls) {
            smt.append(d).append('\n');
        }
        for (String a : sb.asserts) {
            smt.append(a).append('\n');
        }
        smt.append("(check-sat)\n");

        String baseQuery = smt.toString();
        querySymbols.add("__wrapped");
        querySymbols.addAll(sb.witnessLabels.keySet());

        return runZ3(baseQuery, querySymbols, sb.witnessLabels, guards.stream().map(Guard::describe).toList());
    }

    private VerificationResult runZ3(
            String baseQuery,
            List<String> querySymbols,
            Map<String, String> witnessLabels,
            List<String> guardDescs
    ) throws IOException {
        ensureZ3Started();

        z3Writer.write("(reset)\n");
        z3Writer.write(baseQuery);
        z3Writer.flush();

        String statusLine = z3Reader.readLine();
        if (statusLine == null) {
            close();
            return new VerificationResult(Status.UNKNOWN, guardDescs, Map.of(), null, null, null, baseQuery);
        }
        statusLine = statusLine.trim();

        if (statusLine.equals("unsat")) {
            return new VerificationResult(Status.UNSAT, guardDescs, Map.of(), null, null, null, baseQuery);
        }
        if (!statusLine.equals("sat")) {
            return new VerificationResult(Status.UNKNOWN, guardDescs, Map.of(), null, null, null, baseQuery);
        }

        z3Writer.write("(get-value (");
        z3Writer.write(String.join(" ", querySymbols));
        z3Writer.write("))\n(echo \"");
        z3Writer.write(END_MARKER);
        z3Writer.write("\")\n");
        z3Writer.flush();

        StringBuilder modelOut = new StringBuilder();
        String line;
        while ((line = z3Reader.readLine()) != null) {
            if (line.trim().equals(END_MARKER)) {
                break;
            }
            modelOut.append(line).append(' ');
        }

        Map<String, Integer> rawVals = new HashMap<>();
        Matcher m = VALUE_PAIR.matcher(modelOut);
        while (m.find()) {
            int val = (int) Long.parseLong(m.group(2), 16);
            rawVals.put(m.group(1), val);
        }

        Map<String, Integer> witness = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : witnessLabels.entrySet()) {
            Integer v = rawVals.get(e.getKey());
            if (v != null) {
                String lbl = e.getValue();
                if (witness.containsKey(lbl)) {
                    lbl = lbl + "#" + e.getKey();
                }
                witness.put(lbl, v);
            }
        }

        return new VerificationResult(
                Status.SAT,
                guardDescs,
                witness,
                rawVals.get("__op1"),
                rawVals.get("__op2"),
                rawVals.get("__wrapped"),
                baseQuery
        );
    }

    private static List<Guard> collectDominatingGuards(MethodCFG cfg, int candIdx) {
        List<Guard> guards = new ArrayList<>();
        for (int g = 0; g < cfg.size; g++) {
            if (g == candIdx || !cfg.dominates(g, candIdx)) {
                continue;
            }
            if (!(cfg.stmts.get(g) instanceof If ifs)) {
                continue;
            }
            ConditionExp cond = ifs.getCondition();
            if (!IntervalAnalysis.isIntLike(cond.getOperand1().getType())
                    || !IntervalAnalysis.isIntLike(cond.getOperand2().getType())) {
                continue;
            }
            int t = cfg.ifTrueTarget[g];
            int f = cfg.ifFalseTarget[g];
            if (t == f) {
                continue;
            }
            if (t >= 0 && cfg.edgeDominates(g, t, candIdx)) {
                guards.add(new Guard(g, cond, true));
            } else if (f >= 0 && cfg.edgeDominates(g, f, candIdx)) {
                guards.add(new Guard(g, cond, false));
            }
        }
        return guards;
    }

    private static String encodeArithmetic(ArithmeticExp exp, String a, String b) {
        String op = switch (exp.getOperator()) {
            case ADD -> "bvadd";
            case SUB -> "bvsub";
            case MUL -> "bvmul";
            case DIV -> "bvsdiv";
            case REM -> "bvsrem";
        };
        return "(" + op + " " + a + " " + b + ")";
    }

    private static final class SliceBuilder {
        final MethodCFG cfg;
        final IntervalAnalysis.Result stage1;
        final List<String> decls = new ArrayList<>();
        final List<String> asserts = new ArrayList<>();
        final Map<String, String> witnessLabels = new LinkedHashMap<>();
        final Map<String, String> memo = new HashMap<>();
        final Map<String, String> arrayLenSyms = new HashMap<>();
        final Map<String, List<FieldLoadRecord>> fieldLoadSyms = new HashMap<>();
        final Set<String> active = new HashSet<>();
        int nextId = 0;

        SliceBuilder(MethodCFG cfg, IntervalAnalysis.Result stage1) {
            this.cfg = cfg;
            this.stage1 = stage1;
        }

        void bindOperand(String name, Var operand, int atStmt) {
            String value = slice(operand, atStmt);
            decls.add("(declare-const " + name + " (_ BitVec 32))");
            asserts.add("(assert (= " + name + " " + value + "))");
        }

        void emitGuard(Guard g) {
            String lhs = slice(g.cond.getOperand1(), g.stmtIdx);
            String rhs = slice(g.cond.getOperand2(), g.stmtIdx);
            String pred = switch (g.effectiveOp()) {
                case EQ -> "(= " + lhs + " " + rhs + ")";
                case NE -> "(not (= " + lhs + " " + rhs + "))";
                case LT -> "(bvslt " + lhs + " " + rhs + ")";
                case LE -> "(bvsle " + lhs + " " + rhs + ")";
                case GT -> "(bvsgt " + lhs + " " + rhs + ")";
                case GE -> "(bvsge " + lhs + " " + rhs + ")";
            };
            asserts.add("(assert " + pred + ")");
        }

        String slice(Var v, int atStmt) {
            if (v.isConst() && v.getConstValue() instanceof IntLiteral il) {
                return bv32(il.getValue());
            }
            BitSet defs = cfg.getReachingDefs(v, atStmt);
            String key = cfg.varIndex(v) + "@" + defs;
            String existing = memo.get(key);
            if (existing != null) {
                return existing;
            }

            // Cut point if cycle or multiple reaching definitions
            if (defs.cardinality() != 1 || active.contains(key)) {
                return makeFreeSymbol(key, v, atStmt, v.getName());
            }

            int defIdx = defs.nextSetBit(0);
            if (defIdx >= cfg.size) {
                // Method entry / parameter
                return makeFreeSymbol(key, v, atStmt, v.getName());
            }

            active.add(key);
            String result = expandDef(key, v, defIdx, atStmt);
            active.remove(key);
            memo.put(key, result);
            return result;
        }

        private String expandDef(String key, Var v, int defIdx, int useStmt) {
            Stmt s = cfg.stmts.get(defIdx);
            if (s instanceof AssignLiteral al && al.getRValue() instanceof IntLiteral il) {
                return bv32(il.getValue());
            }
            if (s instanceof Copy c) {
                return slice(c.getRValue(), defIdx);
            }
            if (s instanceof Unary u) {
                if (u.getRValue() instanceof ArrayLengthExp ale) {
                    Var base = ale.getBase();
                    String baseKey = cfg.varIndex(base) + "@" + cfg.getReachingDefs(base, defIdx);
                    String sym = arrayLenSyms.get(baseKey);
                    if (sym == null) {
                        sym = fresh("len_" + sanitize(base.getName()));
                        decls.add("(declare-const " + sym + " (_ BitVec 32))");
                        asserts.add("(assert (bvsge " + sym + " #x00000000))");
                        witnessLabels.put(sym, base.getName() + ".length");
                        arrayLenSyms.put(baseKey, sym);
                    }
                    return sym;
                }
                if (u.getRValue() instanceof NegExp ne) {
                    String inner = slice(ne.getOperand(), defIdx);
                    return bindExpr("neg", "(bvneg " + inner + ")");
                }
            }
            if (s instanceof Cast c) {
                CastExp ce = c.getRValue();
                if (IntervalAnalysis.isIntLike(ce.getValue().getType())) {
                    String inner = slice(ce.getValue(), defIdx);
                    Type ct = ce.getCastType();
                    if (ct instanceof ByteType) {
                        return bindExpr("i2b", "((_ sign_extend 24) ((_ extract 7 0) " + inner + "))");
                    }
                    if (ct instanceof ShortType) {
                        return bindExpr("i2s", "((_ sign_extend 16) ((_ extract 15 0) " + inner + "))");
                    }
                    if (ct instanceof CharType) {
                        return bindExpr("i2c", "((_ zero_extend 16) ((_ extract 15 0) " + inner + "))");
                    }
                    if (ct instanceof IntType) {
                        return inner;
                    }
                }
                return makeFreeSymbol(key, v, useStmt, v.getName());
            }
            if (s instanceof Binary b) {
                BinaryExp exp = b.getRValue();
                if (IntervalAnalysis.isIntLike(exp.getOperand1().getType())
                        && IntervalAnalysis.isIntLike(exp.getOperand2().getType())) {
                    String a = slice(exp.getOperand1(), defIdx);
                    String c = slice(exp.getOperand2(), defIdx);
                    String smtExpr = encodeBinary32(exp, a, c);
                    if (smtExpr != null) {
                        return bindExpr("t", smtExpr);
                    }
                }
                return makeFreeSymbol(key, v, useStmt, v.getName());
            }
            if (s instanceof LoadField lf) {
                FieldAccess fa = lf.getFieldAccess();
                FieldRef fref = lf.getFieldRef();
                String baseKey = (fa instanceof InstanceFieldAccess ifa)
                        ? cfg.varIndex(ifa.getBase()) + "@" + cfg.getReachingDefs(ifa.getBase(), defIdx)
                        : "static";
                String fkey = baseKey + ":" + fref;
                List<FieldLoadRecord> prevs = fieldLoadSyms.computeIfAbsent(fkey, k -> new ArrayList<>());
                for (FieldLoadRecord rec : prevs) {
                    if (isFieldUnclobberedBetween(cfg, rec.stmtIdx, defIdx, fref)
                            || isFieldUnclobberedBetween(cfg, defIdx, rec.stmtIdx, fref)) {
                        return rec.symbol;
                    }
                }
                String label = fref.getName();
                String sym = makeFreeSymbol(key, v, useStmt, label);
                prevs.add(new FieldLoadRecord(defIdx, sym));
                return sym;
            }
            // Cut point: external/method call, array load, etc.
            String label = (s instanceof Invoke inv && !inv.isDynamic())
                    ? inv.getMethodRef().getName() + "()"
                    : v.getName();
            return makeFreeSymbol(key, v, useStmt, label);
        }

        private String encodeBinary32(BinaryExp exp, String a, String b) {
            if (exp instanceof ArithmeticExp ae) {
                // A value from a normal Java division or remainder requires a nonzero divisor.
                if (ae.getOperator() == ArithmeticExp.Op.DIV || ae.getOperator() == ArithmeticExp.Op.REM) {
                    asserts.add("(assert (not (= " + b + " #x00000000)))");
                }
                return encodeArithmetic(ae, a, b);
            }
            if (exp instanceof ShiftExp se) {
                String mask = "(bvand " + b + " #x0000001f)";
                return switch (se.getOperator()) {
                    case SHL -> "(bvshl " + a + " " + mask + ")";
                    case SHR -> "(bvashr " + a + " " + mask + ")";
                    case USHR -> "(bvlshr " + a + " " + mask + ")";
                };
            }
            if (exp instanceof BitwiseExp be) {
                return switch (be.getOperator()) {
                    case AND -> "(bvand " + a + " " + b + ")";
                    case OR -> "(bvor " + a + " " + b + ")";
                    case XOR -> "(bvxor " + a + " " + b + ")";
                };
            }
            return null;
        }

        private String bindExpr(String prefix, String expr) {
            String sym = fresh(prefix);
            decls.add("(declare-const " + sym + " (_ BitVec 32))");
            asserts.add("(assert (= " + sym + " " + expr + "))");
            return sym;
        }

        private String makeFreeSymbol(String key, Var v, int atStmt, String label) {
            String sym = fresh("v_" + sanitize(label));
            decls.add("(declare-const " + sym + " (_ BitVec 32))");
            memo.put(key, sym);
            witnessLabels.put(sym, label);

            // Inject sound Stage 1 interval bounds intersected with 32-bit int range
            Interval iv = stage1.getIntervalBefore(atStmt, v).meet(Interval.INT_RANGE);
            if (!iv.isBottom) {
                if (iv.lo != null && iv.lo.compareTo(Interval.INT_MIN) > 0) {
                    asserts.add("(assert (bvsge " + sym + " " + bv32(iv.lo.intValue()) + "))");
                }
                if (iv.hi != null && iv.hi.compareTo(Interval.INT_MAX) < 0) {
                    asserts.add("(assert (bvsle " + sym + " " + bv32(iv.hi.intValue()) + "))");
                }
            }
            return sym;
        }

        private String fresh(String prefix) {
            return prefix + "_" + (++nextId);
        }
    }

    /**
     * Sound check: returns true if `from` dominates `to` and no path from `from` to `to`
     * executes a StoreField to `fieldRef` or an Invoke (which could mutate the field).
     */
    private static boolean isFieldUnclobberedBetween(MethodCFG cfg, int from, int to, FieldRef fieldRef) {
        if (from == to) return true;
        if (!cfg.dominates(from, to)) return false;
        boolean[] vis = new boolean[cfg.size];
        Deque<Integer> q = new ArrayDeque<>();
        vis[to] = true;
        q.add(to);
        while (!q.isEmpty()) {
            int cur = q.poll();
            for (int p : cfg.preds[cur]) {
                if (p == from) {
                    continue;
                }
                if (!cfg.reachable[p]) {
                    continue;
                }
                Stmt s = cfg.stmts.get(p);
                if (s instanceof Invoke) {
                    return false;
                }
                if (s instanceof StoreField sf && sf.getFieldRef().equals(fieldRef)) {
                    return false;
                }
                if (!vis[p]) {
                    vis[p] = true;
                    q.add(p);
                }
            }
        }
        return true;
    }

    private static String bv32(int value) {
        return String.format("#x%08x", value);
    }

    private static String sanitize(String s) {
        String clean = s.replaceAll("[^A-Za-z0-9_]", "_");
        if (clean.isEmpty() || Character.isDigit(clean.charAt(0))) {
            clean = "s_" + clean;
        }
        return clean;
    }
}
