package soc;

import pascal.taie.ir.IR;
import pascal.taie.ir.exp.ArithmeticExp;
import pascal.taie.ir.exp.ArrayLengthExp;
import pascal.taie.ir.exp.LValue;
import pascal.taie.ir.exp.RValue;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.proginfo.ExceptionEntry;
import pascal.taie.ir.stmt.Binary;
import pascal.taie.ir.stmt.Cast;
import pascal.taie.ir.stmt.Goto;
import pascal.taie.ir.stmt.If;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.LoadArray;
import pascal.taie.ir.stmt.LoadField;
import pascal.taie.ir.stmt.Monitor;
import pascal.taie.ir.stmt.New;
import pascal.taie.ir.stmt.Return;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.ir.stmt.StoreArray;
import pascal.taie.ir.stmt.StoreField;
import pascal.taie.ir.stmt.SwitchStmt;
import pascal.taie.ir.stmt.Throw;
import pascal.taie.ir.stmt.Unary;
import pascal.taie.language.classes.JMethod;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lightweight indexed CFG for a Tai-e IR with normal and conservative try-catch
 * exception edges, pruning normal fall-through after Throw, Return, and
 * CHA-verified alwaysThrows calls, with dominators, loop back-edges, and
 * reaching definitions.
 */
public final class MethodCFG {

    public final IR ir;
    public final List<Stmt> stmts;
    public final int size;
    public final int[][] succs;
    public final int[][] preds;
    public final int[][] normalSuccs;
    public final int[][] normalPreds;
    public final int[][] excSuccs;
    public final int[][] excPreds;
    public final int[] ifTrueTarget;
    public final int[] ifFalseTarget;
    public final boolean[] reachable;
    public final BitSet[] dom;
    public final boolean[] isLoopHeader;
    public final List<Var> allVars;
    public final int numVars;
    private final Map<Var, Integer> varIds;

    // Reaching definitions: per stmt, BitSet of stmt indices (0..size-1) that define a Var.
    // Virtual index `size + varIdx` represents initial definition (param / uninitialized at entry).
    private BitSet[] reachIn;
    private Map<Var, BitSet> varDefMask;

    public MethodCFG(IR ir, Set<JMethod> alwaysThrows) {
        this.ir = ir;
        this.stmts = ir.getStmts();
        this.size = stmts.size();
        this.ifTrueTarget = new int[size];
        this.ifFalseTarget = new int[size];
        Arrays.fill(ifTrueTarget, -1);
        Arrays.fill(ifFalseTarget, -1);

        @SuppressWarnings("unchecked")
        List<Integer>[] succList = new List[size];
        @SuppressWarnings("unchecked")
        List<Integer>[] predList = new List[size];
        @SuppressWarnings("unchecked")
        List<Integer>[] normSuccList = new List[size];
        @SuppressWarnings("unchecked")
        List<Integer>[] normPredList = new List[size];
        @SuppressWarnings("unchecked")
        List<Integer>[] excSuccList = new List[size];
        @SuppressWarnings("unchecked")
        List<Integer>[] excPredList = new List[size];
        for (int i = 0; i < size; i++) {
            succList[i] = new ArrayList<>(2);
            predList[i] = new ArrayList<>(2);
            normSuccList[i] = new ArrayList<>(2);
            normPredList[i] = new ArrayList<>(2);
            excSuccList[i] = new ArrayList<>(1);
            excPredList[i] = new ArrayList<>(1);
        }

        for (int i = 0; i < size; i++) {
            Stmt s = stmts.get(i);
            if (s instanceof Goto g) {
                addNormalEdge(i, g.getTarget().getIndex(), succList, predList, normSuccList, normPredList);
            } else if (s instanceof If ifs) {
                int t = ifs.getTarget().getIndex();
                ifTrueTarget[i] = t;
                addNormalEdge(i, t, succList, predList, normSuccList, normPredList);
                if (i + 1 < size) {
                    ifFalseTarget[i] = i + 1;
                    addNormalEdge(i, i + 1, succList, predList, normSuccList, normPredList);
                }
            } else if (s instanceof SwitchStmt sw) {
                int from = i;
                sw.getCaseTargets().forEach(p ->
                        addNormalEdge(from, p.second().getIndex(), succList, predList, normSuccList, normPredList));
                addNormalEdge(i, sw.getDefaultTarget().getIndex(), succList, predList, normSuccList, normPredList);
            } else if (s instanceof Return || s instanceof Throw) {
                // No normal successors
            } else if (s instanceof Invoke inv && isAlwaysThrowsCall(inv, alwaysThrows)) {
                // Prune unreachable normal fall-through after CHA-verified alwaysThrows helper
            } else if (s.canFallThrough() && i + 1 < size) {
                addNormalEdge(i, i + 1, succList, predList, normSuccList, normPredList);
            }
        }

        // Conservative exception control-flow edges for try [start, end) -> catch handler
        for (ExceptionEntry entry : ir.getExceptionEntries()) {
            int startIdx = entry.start().getIndex();
            int endIdx = entry.end().getIndex();
            int handlerIdx = entry.handler().getIndex();
            for (int i = Math.max(0, startIdx); i < endIdx && i < size; i++) {
                if (mayThrow(stmts.get(i))) {
                    addEdge(i, handlerIdx, succList, predList);
                    addEdge(i, handlerIdx, excSuccList, excPredList);
                }
            }
        }

        this.succs = toIntArrays(succList);
        this.preds = toIntArrays(predList);
        this.normalSuccs = toIntArrays(normSuccList);
        this.normalPreds = toIntArrays(normPredList);
        this.excSuccs = toIntArrays(excSuccList);
        this.excPreds = toIntArrays(excPredList);
        this.reachable = computeReachable();
        this.dom = computeDominators();
        this.isLoopHeader = computeLoopHeaders();

        this.varIds = new IdentityHashMap<>();
        List<Var> vars = new ArrayList<>();
        for (Var v : ir.getVars()) {
            registerVar(v, vars);
        }
        for (Stmt s : stmts) {
            s.getDef().ifPresent(lv -> {
                if (lv instanceof Var v) registerVar(v, vars);
            });
            for (RValue rv : s.getUses()) {
                if (rv instanceof Var v) registerVar(v, vars);
            }
        }
        this.allVars = vars;
        this.numVars = vars.size();
    }

    private void registerVar(Var v, List<Var> vars) {
        if (!varIds.containsKey(v)) {
            varIds.put(v, vars.size());
            vars.add(v);
        }
    }

    public int varIndex(Var v) {
        Integer idx = varIds.get(v);
        if (idx == null) {
            throw new IllegalStateException("Unregistered Var in IR: " + v);
        }
        return idx;
    }

    private static boolean isAlwaysThrowsCall(Invoke inv, Set<JMethod> alwaysThrows) {
        if (alwaysThrows.isEmpty() || inv.isDynamic()) {
            return false;
        }
        Set<JMethod> targets = Summaries.resolveTargets(inv);
        if (targets.isEmpty()) {
            return false;
        }
        for (JMethod t : targets) {
            if (!alwaysThrows.contains(t)) {
                return false;
            }
        }
        return true;
    }

    private static boolean mayThrow(Stmt s) {
        if (s instanceof Throw || s instanceof Invoke || s instanceof New
                || s instanceof LoadField || s instanceof StoreField
                || s instanceof LoadArray || s instanceof StoreArray
                || s instanceof Cast || s instanceof Monitor) {
            return true;
        }
        if (s instanceof Unary u && u.getRValue() instanceof ArrayLengthExp) {
            return true;
        }
        if (s instanceof Binary b && b.getRValue() instanceof ArithmeticExp ae) {
            ArithmeticExp.Op op = ae.getOperator();
            return op == ArithmeticExp.Op.DIV || op == ArithmeticExp.Op.REM;
        }
        return false;
    }

    private static void addNormalEdge(
            int from, int to,
            List<Integer>[] succList, List<Integer>[] predList,
            List<Integer>[] normSuccList, List<Integer>[] normPredList
    ) {
        addEdge(from, to, succList, predList);
        addEdge(from, to, normSuccList, normPredList);
    }

    private static void addEdge(int from, int to, List<Integer>[] succList, List<Integer>[] predList) {
        if (to < 0 || to >= succList.length) {
            return;
        }
        if (!succList[from].contains(to)) {
            succList[from].add(to);
            predList[to].add(from);
        }
    }

    private static int[][] toIntArrays(List<Integer>[] lists) {
        int[][] arr = new int[lists.length][];
        for (int i = 0; i < lists.length; i++) {
            List<Integer> l = lists[i];
            arr[i] = new int[l.size()];
            for (int j = 0; j < l.size(); j++) {
                arr[i][j] = l.get(j);
            }
        }
        return arr;
    }

    private boolean[] computeReachable() {
        boolean[] vis = new boolean[size];
        if (size == 0) {
            return vis;
        }
        Deque<Integer> q = new ArrayDeque<>();
        vis[0] = true;
        q.add(0);
        while (!q.isEmpty()) {
            int u = q.poll();
            for (int v : succs[u]) {
                if (!vis[v]) {
                    vis[v] = true;
                    q.add(v);
                }
            }
        }
        return vis;
    }

    private BitSet[] computeDominators() {
        BitSet[] d = new BitSet[size];
        if (size == 0) {
            return d;
        }
        BitSet allReach = new BitSet(size);
        for (int i = 0; i < size; i++) {
            if (reachable[i]) {
                allReach.set(i);
            }
        }
        d[0] = new BitSet(size);
        d[0].set(0);
        for (int i = 1; i < size; i++) {
            if (reachable[i]) {
                d[i] = (BitSet) allReach.clone();
            } else {
                d[i] = new BitSet(size);
            }
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int n = 1; n < size; n++) {
                if (!reachable[n]) {
                    continue;
                }
                BitSet next = null;
                for (int p : preds[n]) {
                    if (!reachable[p]) {
                        continue;
                    }
                    if (next == null) {
                        next = (BitSet) d[p].clone();
                    } else {
                        next.and(d[p]);
                    }
                }
                if (next == null) {
                    next = new BitSet(size);
                }
                next.set(n);
                if (!next.equals(d[n])) {
                    d[n] = next;
                    changed = true;
                }
            }
        }
        return d;
    }

    private boolean[] computeLoopHeaders() {
        boolean[] header = new boolean[size];
        for (int u = 0; u < size; u++) {
            if (!reachable[u]) {
                continue;
            }
            for (int v : succs[u]) {
                if (dominates(v, u)) {
                    header[v] = true;
                }
            }
        }
        return header;
    }

    public boolean dominates(int a, int b) {
        return reachable[b] && dom[b].get(a);
    }

    public boolean isBackEdge(int from, int to) {
        return dominates(to, from);
    }

    /**
     * Exact edge dominance: every path from entry (0) to target passes through edge (from -> to).
     */
    public boolean edgeDominates(int from, int to, int target) {
        if (!reachable[target] || !dominates(from, target) || !dominates(to, target)) {
            return false;
        }
        if (from == target) {
            return false;
        }
        boolean[] vis = new boolean[size];
        Deque<Integer> q = new ArrayDeque<>();
        vis[0] = true;
        q.add(0);
        while (!q.isEmpty()) {
            int u = q.poll();
            if (u == target) {
                return false;
            }
            for (int v : succs[u]) {
                if (u == from && v == to) {
                    continue;
                }
                if (!vis[v]) {
                    vis[v] = true;
                    q.add(v);
                }
            }
        }
        return true;
    }

    public boolean hasReachableReturn() {
        for (int i = 0; i < size; i++) {
            if (reachable[i] && stmts.get(i) instanceof Return) {
                return true;
            }
        }
        return false;
    }

    /**
     * Lazily computes reaching definitions for Stage 2 backward slicing.
     */
    public void ensureReachingDefs() {
        if (reachIn != null) {
            return;
        }
        int totalBits = size + numVars;
        varDefMask = new HashMap<>();
        Var[] defVar = new Var[size];

        for (int i = 0; i < size; i++) {
            LValue lv = stmts.get(i).getDef().orElse(null);
            if (lv instanceof Var v) {
                defVar[i] = v;
                varDefMask.computeIfAbsent(v, k -> new BitSet(totalBits)).set(i);
            }
        }
        BitSet entryDefs = new BitSet(totalBits);
        for (int idx = 0; idx < numVars; idx++) {
            Var v = allVars.get(idx);
            int entryBit = size + idx;
            varDefMask.computeIfAbsent(v, k -> new BitSet(totalBits)).set(entryBit);
            entryDefs.set(entryBit);
        }

        reachIn = new BitSet[size];
        BitSet[] reachOut = new BitSet[size];
        for (int i = 0; i < size; i++) {
            reachIn[i] = new BitSet(totalBits);
            reachOut[i] = new BitSet(totalBits);
        }

        Deque<Integer> work = new ArrayDeque<>();
        boolean[] inWork = new boolean[size];
        for (int i = 0; i < size; i++) {
            if (reachable[i]) {
                work.add(i);
                inWork[i] = true;
            }
        }

        while (!work.isEmpty()) {
            int n = work.poll();
            inWork[n] = false;

            BitSet in = new BitSet(totalBits);
            if (n == 0) {
                in.or(entryDefs);
            }
            for (int p : normalPreds[n]) {
                if (reachable[p]) {
                    in.or(reachOut[p]);
                }
            }
            for (int p : excPreds[n]) {
                if (reachable[p]) {
                    in.or(reachIn[p]);
                }
            }
            boolean inChanged = !in.equals(reachIn[n]);
            reachIn[n] = in;
            if (inChanged) {
                for (int s : excSuccs[n]) {
                    if (reachable[s] && !inWork[s]) {
                        work.add(s);
                        inWork[s] = true;
                    }
                }
            }

            BitSet out = (BitSet) in.clone();
            if (defVar[n] != null) {
                out.andNot(varDefMask.get(defVar[n]));
                out.set(n);
            }
            if (!out.equals(reachOut[n])) {
                reachOut[n] = out;
                for (int s : normalSuccs[n]) {
                    if (reachable[s] && !inWork[s]) {
                        work.add(s);
                        inWork[s] = true;
                    }
                }
            }
        }
    }

    /**
     * Returns all reaching definition indices of `v` just before `stmtIdx`.
     * An index in [0, size) is a Stmt index; an index >= size means entry (parameter/unassigned).
     */
    public BitSet getReachingDefs(Var v, int stmtIdx) {
        ensureReachingDefs();
        BitSet mask = varDefMask.get(v);
        if (mask == null) {
            return new BitSet();
        }
        BitSet res = (BitSet) reachIn[stmtIdx].clone();
        res.and(mask);
        return res;
    }

    /**
     * Returns the unique defining statement index in [0, size) for `v` at `stmtIdx`,
     * or -1 if `v` is defined at entry or has multiple reaching definitions.
     */
    public int getUniqueDefStmt(Var v, int stmtIdx) {
        BitSet defs = getReachingDefs(v, stmtIdx);
        if (defs.cardinality() != 1) {
            return -1;
        }
        int idx = defs.nextSetBit(0);
        return idx < size ? idx : -1;
    }
}
