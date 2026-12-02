
package sat;

import fr.uga.pddl4j.parser.DefaultParsedProblem;
import fr.uga.pddl4j.plan.Plan;
import fr.uga.pddl4j.plan.SequentialPlan;
import fr.uga.pddl4j.planners.AbstractPlanner;
import fr.uga.pddl4j.problem.DefaultProblem;
import fr.uga.pddl4j.problem.Problem;
import fr.uga.pddl4j.problem.operator.Action;
import fr.uga.pddl4j.problem.operator.ConditionalEffect;
import fr.uga.pddl4j.util.BitVector;
import org.sat4j.core.VecInt;
import org.sat4j.specs.ContradictionException;
import org.sat4j.specs.ISolver;
import org.sat4j.specs.TimeoutException;
import org.sat4j.minisat.SolverFactory;
import picocli.CommandLine;

import java.util.ArrayList;
import java.util.List;

/**
 * A SAT-based planner for PDDL4J.
 *
 * <p>The planning problem is translated, for an increasing plan length T = 0, 1, 2, ..., into a
 * propositional formula in CNF (Kautz &amp; Selman "linear" encoding, see "Automated Planning:
 * Theory and Practice", chapter 7). The formula is solved with SAT4J. As soon as a formula is
 * satisfiable, the model is decoded into a sequential plan. Because T is increased one by one and
 * at most one action is allowed per step, the returned plan is optimal in the number of actions.</p>
 *
 * <p>Variables (all indices start at 1 for SAT4J):</p>
 * <ul>
 *   <li>{@code fluent(t, f)}, t in [0, T]: fluent f holds at time step t;</li>
 *   <li>{@code action(t, a)}, t in [0, T-1]: action a is executed between t and t+1;</li>
 *   <li>auxiliary variables used by the sequential-counter encoding of "at most one action per step".</li>
 * </ul>
 *
 * <p>Clauses:</p>
 * <ol>
 *   <li>initial state: every fluent is fixed at step 0 (closed world assumption);</li>
 *   <li>goal: positive (negative) goal fluents are true (false) at step T;</li>
 *   <li>preconditions: a_t -> p_t (resp. not p_t);</li>
 *   <li>effects: a_t -> e_{t+1} (resp. not e_{t+1});</li>
 *   <li>explanatory frame axioms: if f changes between t and t+1, one action that explains the change
 *       is executed at t;</li>
 *   <li>at most one action per step.</li>
 * </ol>
 *
 * <p>Only STRIPS-like actions (no conditional effects with a non empty condition) are supported.</p>
 */
@CommandLine.Command(name = "SATPlanner",
    version = "SATPlanner 1.0",
    description = "Solves a specified planning problem by translating it into SAT (SAT4J).",
    sortOptions = false,
    mixinStandardHelpOptions = true,
    headerHeading = "Usage:%n",
    synopsisHeading = "%n",
    descriptionHeading = "%nDescription:%n%n",
    parameterListHeading = "%nParameters:%n",
    optionListHeading = "%nOptions:%n")
public class SATPlanner extends AbstractPlanner {

    /** Maximal number of steps tried before giving up. */
    private int maxSteps = 200;

    @CommandLine.Option(names = {"-m", "--max-steps"}, defaultValue = "200", paramLabel = "<maxSteps>",
        description = "Maximal plan length explored (default: ${DEFAULT-VALUE}).")
    public void setMaxSteps(final int maxSteps) {
        if (maxSteps < 0) {
            throw new IllegalArgumentException("maxSteps must be >= 0");
        }
        this.maxSteps = maxSteps;
    }

    public int getMaxSteps() {
        return this.maxSteps;
    }

    // ------------------------------------------------------------------------------------------
    // Planner interface
    // ------------------------------------------------------------------------------------------

    @Override
    public Problem instantiate(final DefaultParsedProblem problem) {
        final Problem pb = new DefaultProblem(problem);
        pb.instantiate();
        return pb;
    }

    @Override
    public boolean isSupported(final Problem problem) {
        for (final Action a : problem.getActions()) {
            for (final ConditionalEffect ce : a.getConditionalEffects()) {
                final BitVector pos = ce.getCondition().getPositiveFluents();
                final BitVector neg = ce.getCondition().getNegativeFluents();
                if (!pos.isEmpty() || !neg.isEmpty()) {
                    return false; // conditional effects are not supported
                }
            }
        }
        return true;
    }

    /** Ground action in a compact form: sets of fluent indices. */
    private static final class Op {
        int[] prePos, preNeg, addEff, delEff;
    }

    @Override
    public Plan solve(final Problem problem) {
        final long deadline = System.currentTimeMillis() + 1000L * this.getTimeout();

        final int nF = problem.getFluents().size();
        final int nA = problem.getActions().size();
        final Op[] ops = new Op[nA];
        for (int i = 0; i < nA; i++) {
            ops[i] = toOp(problem.getActions().get(i));
        }
        final int[] init = toArray(problem.getInitialState().getPositiveFluents());
        final int[] goalPos = toArray(problem.getGoal().getPositiveFluents());
        final int[] goalNeg = toArray(problem.getGoal().getNegativeFluents());

        // adders[f] (resp. deleters[f]) = actions that add (resp. delete) fluent f
        final List<List<Integer>> adders = new ArrayList<>(nF);
        final List<List<Integer>> deleters = new ArrayList<>(nF);
        for (int f = 0; f < nF; f++) {
            adders.add(new ArrayList<>());
            deleters.add(new ArrayList<>());
        }
        for (int a = 0; a < nA; a++) {
            for (final int f : ops[a].addEff) {
                adders.get(f).add(a);
            }
            for (final int f : ops[a].delEff) {
                deleters.get(f).add(a);
            }
        }

        for (int steps = 0; steps <= this.maxSteps; steps++) {
            if (System.currentTimeMillis() >= deadline) {
                return null;
            }
            final long remaining = (deadline - System.currentTimeMillis()) / 1000L;
            final int[] model;
            try {
                model = encodeAndSolve(nF, nA, ops, init, goalPos, goalNeg, adders, deleters, steps,
                    (int) Math.max(1, remaining));
            } catch (final TimeoutException e) {
                return null;
            }
            if (model != null) {
                return decode(problem, model, nF, nA, steps);
            }
        }
        return null;
    }

    // ------------------------------------------------------------------------------------------
    // Encoding
    // ------------------------------------------------------------------------------------------

    private static int fluentVar(final int t, final int f, final int nF) {
        return t * nF + f + 1;
    }

    private static int actionVar(final int t, final int a, final int nF, final int nA, final int steps) {
        return (steps + 1) * nF + t * nA + a + 1;
    }

    /**
     * Builds the CNF for a plan of {@code steps} steps and runs SAT4J on it.
     *
     * @return the SAT4J model (array of signed literals) or {@code null} if the formula is UNSAT.
     */
    private int[] encodeAndSolve(final int nF, final int nA, final Op[] ops, final int[] init,
                                 final int[] goalPos, final int[] goalNeg,
                                 final List<List<Integer>> adders, final List<List<Integer>> deleters,
                                 final int steps, final int timeoutSeconds) throws TimeoutException {
        final int actionBase = (steps + 1) * nF;
        final int auxBase = actionBase + steps * nA;
        final int nAux = nA > 1 ? steps * (nA - 1) : 0;
        final int nVars = auxBase + nAux;

        final ISolver solver = SolverFactory.newDefault();
        solver.setTimeout(timeoutSeconds);
        solver.newVar(Math.max(nVars, 1));

        try {
            // 1. initial state (closed world): all fluents are fixed at step 0
            final boolean[] inInit = new boolean[nF];
            for (final int f : init) {
                inInit[f] = true;
            }
            for (int f = 0; f < nF; f++) {
                final int v = fluentVar(0, f, nF);
                solver.addClause(new VecInt(new int[] {inInit[f] ? v : -v}));
            }

            // 2. goal at step T
            for (final int f : goalPos) {
                solver.addClause(new VecInt(new int[] {fluentVar(steps, f, nF)}));
            }
            for (final int f : goalNeg) {
                solver.addClause(new VecInt(new int[] {-fluentVar(steps, f, nF)}));
            }

            for (int t = 0; t < steps; t++) {
                // 3 & 4. preconditions and effects
                for (int a = 0; a < nA; a++) {
                    final int av = actionVar(t, a, nF, nA, steps);
                    for (final int f : ops[a].prePos) {
                        solver.addClause(new VecInt(new int[] {-av, fluentVar(t, f, nF)}));
                    }
                    for (final int f : ops[a].preNeg) {
                        solver.addClause(new VecInt(new int[] {-av, -fluentVar(t, f, nF)}));
                    }
                    for (final int f : ops[a].addEff) {
                        solver.addClause(new VecInt(new int[] {-av, fluentVar(t + 1, f, nF)}));
                    }
                    for (final int f : ops[a].delEff) {
                        solver.addClause(new VecInt(new int[] {-av, -fluentVar(t + 1, f, nF)}));
                    }
                }

                // 5. explanatory frame axioms
                for (int f = 0; f < nF; f++) {
                    final int before = fluentVar(t, f, nF);
                    final int after = fluentVar(t + 1, f, nF);
                    // (f_t and not f_{t+1}) -> OR deleters
                    final List<Integer> del = deleters.get(f);
                    final int[] c1 = new int[2 + del.size()];
                    c1[0] = -before;
                    c1[1] = after;
                    for (int i = 0; i < del.size(); i++) {
                        c1[2 + i] = actionVar(t, del.get(i), nF, nA, steps);
                    }
                    solver.addClause(new VecInt(c1));
                    // (not f_t and f_{t+1}) -> OR adders
                    final List<Integer> add = adders.get(f);
                    final int[] c2 = new int[2 + add.size()];
                    c2[0] = before;
                    c2[1] = -after;
                    for (int i = 0; i < add.size(); i++) {
                        c2[2 + i] = actionVar(t, add.get(i), nF, nA, steps);
                    }
                    solver.addClause(new VecInt(c2));
                }

                // 6. at most one action per step (sequential counter, O(nA) clauses)
                if (nA > 1) {
                    final int sBase = auxBase + t * (nA - 1); // s_i = sBase + i + 1, i in [0, nA-2]
                    for (int i = 0; i < nA - 1; i++) {
                        final int xi = actionVar(t, i, nF, nA, steps);
                        final int si = sBase + i + 1;
                        solver.addClause(new VecInt(new int[] {-xi, si}));
                        if (i > 0) {
                            solver.addClause(new VecInt(new int[] {-(sBase + i), si}));
                            solver.addClause(new VecInt(new int[] {-xi, -(sBase + i)}));
                        }
                    }
                    solver.addClause(new VecInt(new int[] {
                        -actionVar(t, nA - 1, nF, nA, steps), -(sBase + nA - 1)}));
                }
            }

            return solver.isSatisfiable() ? solver.model() : null;
        } catch (final ContradictionException e) {
            return null; // trivially unsatisfiable
        }
    }

    // ------------------------------------------------------------------------------------------
    // Decoding
    // ------------------------------------------------------------------------------------------

    /** Extracts the actions set to true in the model, step by step. */
    private Plan decode(final Problem problem, final int[] model, final int nF, final int nA,
                        final int steps) {
        final boolean[] value = new boolean[model.length + 1];
        for (final int lit : model) {
            if (lit > 0 && lit < value.length) {
                value[lit] = true;
            }
        }
        // Debug trace: run with  java -Dsat.debug=true ...  (written on stderr)
        final boolean debug = Boolean.getBoolean("sat.debug");
        if (debug) {
            System.err.println("[SAT] model found for T=" + steps + " (fluents=" + nF + ", actions=" + nA
                + ", model size=" + model.length + ")");
        }
        final SequentialPlan plan = new SequentialPlan();
        int position = 0;
        for (int t = 0; t < steps; t++) {
            int count = 0;
            for (int a = 0; a < nA; a++) {
                if (value[actionVar(t, a, nF, nA, steps)]) {
                    // at most one action per step is encoded; keep every true action anyway so that
                    // an encoding error shows up as an invalid plan instead of being hidden
                    plan.add(position++, problem.getActions().get(a));
                    count++;
                    if (debug) {
                        System.err.println("[SAT] step " + t + ": " + problem.toString(problem.getActions().get(a)));
                    }
                }
            }
            if (debug && count != 1) {
                System.err.println("[SAT] WARNING: step " + t + " has " + count + " actions");
            }
        }
        return plan;
    }

    // ------------------------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------------------------

    private static Op toOp(final Action action) {
        final Op op = new Op();
        op.prePos = toArray(action.getPrecondition().getPositiveFluents());
        op.preNeg = toArray(action.getPrecondition().getNegativeFluents());
        final BitVector add = new BitVector();
        final BitVector del = new BitVector();
        for (final ConditionalEffect ce : action.getConditionalEffects()) {
            add.or(ce.getEffect().getPositiveFluents());
            del.or(ce.getEffect().getNegativeFluents());
        }
        op.addEff = toArray(add);
        op.delEff = toArray(del);
        return op;
    }

    private static int[] toArray(final BitVector bits) {
        final int[] result = new int[bits.cardinality()];
        int k = 0;
        for (int i = bits.nextSetBit(0); i >= 0; i = bits.nextSetBit(i + 1)) {
            result[k++] = i;
        }
        return result;
    }

    /**
     * Entry point: {@code java -cp sat-planner-all.jar sat.SATPlanner domain.pddl problem.pddl [-t timeout]}.
     */
    public static void main(final String[] args) {
        try {
            final SATPlanner planner = new SATPlanner();
            final CommandLine cmd = new CommandLine(planner);
            cmd.execute(args);
        } catch (final IllegalArgumentException e) {
            System.err.println(e.getMessage());
        }
    }
}
