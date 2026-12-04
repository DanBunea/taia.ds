# State machines

The state machines are [taia.state-machines](https://github.com/DanBunea/taia.state-machines), a
library taia.ds depends on: a hierarchical state machine as a data literal, interpreted by one
function, `transition`. The Datastar pipeline calls it as

```clojure
(transition machine ctx [:EVENT event-params] {:state-key :state})
```

and renders whatever comes back.

## Shape

```clojure
(def machine
  {:id      :wizard
   :initial [:editing :details]                 ; keyword, or vector for a nested start
   :on      {:RESET {:target [:editing :details] :actions reset}}   ; machine-wide events
   :states  {:editing {:states {:details {:on {:NEXT [{:target :address :cond name-ok? :actions clear-error}
                                                      {:actions (set-error "Name is required")}]}}
                                :address {:on {:BACK :details :NEXT :review}}
                                :review  {:on {:SUBMIT {:target [:saving]}}}}}
             :saving  {:invoke {:id :save :src save!
                                :on-done  {:target [:done] :actions keep-receipt}
                                :on-error {:target [:editing :review] :actions keep-error}}}
             :done    {}}})
```

## Transitions

A value under `:on {:EVENT …}` is one of:

| Form | Meaning |
|------|---------|
| `:target-state` | go there |
| `{:target :x :actions f}` | go there after running `f` |
| `{:actions f}` | stay in the current state, run `f` |
| `{}` | stay, do nothing — the idiom for "this event is fine here" |
| `[{:cond c1 …} {:cond c2 …} {…}]` | the first option whose `:cond` passes (or has none) |

- `:actions` is `(fn [ctx event-params] -> ctx)`. It is the **only** place state changes; return
  the whole ctx.
- `:cond` is `(fn [ctx event-params] -> boolean)` and sees `:memory`, so validation is a guard.
- Lookup order: the machine's `:on` first, then the current state's `:on` (for nested states, the
  leaf's). An event handled nowhere is **dropped with a warning**, not thrown — see
  [Gotchas](gotchas.md#an-unhandled-event-is-dropped-not-thrown).

## Nested states

State is a path: `[:editing :address]`. Inside a nested state, `:target :review` is **relative**
(it replaces the last segment). To leave the parent give the full path: `:target [:saving]`, and a
single-element vector collapses to the keyword `:saving`. In the signal store the state is the
JSON array `["editing","address"]`; the pipeline coerces it back to keywords.

## Invokes

A state with `:invoke` runs its `:src` as soon as the state is entered, in the component flow's
`:invoke` proc; its outcome is the event of the next step:

- `:src` is `(fn [ctx] -> result)`. It gets the ctx only — **not the event params**. Capture any
  param you need in the transition's `:actions` first, then read it from ctx.
- Return value → `:on-done`, whose `:actions` is `(fn [ctx result] -> ctx)`; the result is not
  merged automatically.
- `(throw (ex-info msg data))` → `:on-error`, whose `:actions` is `(fn [ctx ex-data] -> ctx)`.
- `:on-done` / `:on-error` accept the same forms as transitions, including conditional vectors
  (`:cond` there is `(fn [ctx result])`). If the target state has an invoke too, it runs next.

A one-shot request waits for the last step, so its render fn never sees the invoking state unless
an error path lands there: it goes `review → saving → done` in one call. A connected component's
flow renders every step: `saving` is pushed while the `:src` runs, then `done`.

## Testing a machine

`taia.state-machines.core` exposes `transition` and `make-machine-testable`;
`taia.state-machines.test-helpers` adds a declarative runner, `test-machine`, which asserts the target and the ordered trace of action/invoke names per
`[from-state event]` without running actions or invokes. The counter and live counter controllers
use it; [Testing components](testing.md#testing-the-machine-alone) has an example. The pipeline
tests in the examples suite cover the machine and the render together.

## If you know XState

The machine is an [XState](https://stately.ai/docs/xstate)-style statechart as a Clojure map.

| XState | taia.ds |
|--------|---------|
| `states`, nested `states` | `:states`, nested `:states` |
| `initial: 'a'` | `:initial :a`, or `[:a :b]` to start inside a nested state |
| `on: { EVENT: 'target' }` | `:on {:EVENT :target}`; targets are relative to the parent, a vector leaves it |
| `on: { EVENT: { target, guard, actions } }` | `{:target … :cond … :actions …}`; several options as a vector, the first passing `:cond` wins |
| root-level `on` | machine-wide `:on` |
| `actions` / `assign` | `:actions`, a pure `(fn [ctx event] -> ctx)` returning the new ctx |
| `invoke: { src, onDone, onError }` | `:invoke {:src f :on-done {…} :on-error {…}}`; `src` is `(fn [ctx] -> result)`; a one-shot request waits for it |
| `machine.transition(state, event)` | `(transition machine ctx [:EVENT params] {:state-key :state})` |
| `type: 'parallel'`, history states, `after`, `entry` / `exit`, actors | not supported |

The wizard machine from the examples, as a state diagram (a `NEXT` whose guard fails stays put and sets `:error`; the machine-wide `RESET` returns to `details`):

```mermaid
stateDiagram-v2
  direction LR
  [*] --> editing
  state editing {
    direction LR
    [*] --> details
    details --> address : NEXT [name ok]
    address --> review : NEXT [address ok]
    address --> details : BACK
    review --> address : BACK
  }
  review --> saving : SUBMIT
  saving --> done : save! ok / keep receipt
  saving --> review : save! failed / keep error
```
