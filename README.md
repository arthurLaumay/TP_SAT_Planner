# SAT planner for PDDL4J

Team: _<student 1>_, _<student 2>_ — Repository: _<link>_

A planner that translates a (STRIPS) planning problem into SAT, solves it with **SAT4J**, and decodes
the model into a plan. Implemented in Java on top of PDDL4J 4.0.0 (`src/main/java/sat/SATPlanner.java`).

## Encoding (Kautz & Selman, explanatory frame axioms)

For a plan length `T` (tried for T = 0, 1, 2, … so the first plan found has the minimal number of actions):

| Variables | Meaning |
|---|---|
| `f@t`, t ∈ [0..T] | fluent `f` is true at step `t` |
| `a@t`, t ∈ [0..T-1] | action `a` is executed between `t` and `t+1` |
| auxiliary | sequential counter for "at most one action per step" |

| Clauses | Form |
|---|---|
| Initial state | unit clause for every fluent at step 0 (closed world) |
| Goal | positive / negated goal fluents at step `T` |
| Preconditions | `¬a@t ∨ p@t` (or `¬p@t`) |
| Effects | `¬a@t ∨ e@(t+1)` (or `¬e@(t+1)`) |
| Frame axioms | `f@t ∧ ¬f@(t+1) → ∨ deleters(f)@t` and `¬f@t ∧ f@(t+1) → ∨ adders(f)@t` |
| Mutex | at most one action per step (sequential counter, O(#actions) clauses) |

Decoding: for each step `t`, the action variable set to true in the SAT4J model is appended to the plan.
Not supported: conditional effects with a non-empty condition (`isSupported` returns false).

## Build and run

```bash
mvn package
java -cp target/sat-planner-1.0-all.jar sat.SATPlanner domain.pddl problem.pddl -t 120
```

Validate a plan with VAL (<https://github.com/KCL-Planning/VAL>):
`Validate -v domain.pddl problem.pddl plan.txt` (write the printed plan in `plan.txt`).

## Comparison with HSP

```bash
python3 compare.py --jar target/sat-planner-1.0-all.jar --timeout 60 \
  --bench blocksworld=<dir> depot=<dir> gripper=<dir> logistics=<dir>
```

The benchmarks are those shipped with PDDL4J (`src/test/resources/benchmarks/pddl/ipc2000|ipc2002/...`).
The script writes `results/results.csv` and 8 figures `results/<domain>_<time|makespan>.png`
(problems on the X axis ordered from the simplest to the most difficult for HSP).

## Question: are SAT-encoded random 3-SAT instances harder than the originals?

(Opinion, to be checked experimentally.) Encoding a random 3-SAT formula as a planning problem and then
back to SAT gives a formula that is **equisatisfiable** with the original but no longer a uniform random
3-SAT instance:

* It is **larger** (more variables and clauses: time-indexed copies of fluents, action variables,
  frame axioms, mutexes), so each solver step costs more, and the formula has a much higher
  clause/variable ratio, mostly made of binary clauses. The 4.27 threshold, defined for uniform random
  3-SAT, does not apply directly to it.
* It is **structured**: unit propagation from the initial state/goal and the many binary clauses
  remove a large part of the variables quickly, which partly compensates for the size.
* The **hard core** is unchanged: deciding the original formula is still required, so we expect the
  hardness peak to stay tied to the original ratio `r ≈ 4.27` (easy–hard–easy pattern preserved),
  with the encoded instances not easier in practice and often somewhat harder (bigger, with
  an extra layer of search), rather than having no impact.
