(ns taia.ds.datastar.domain.event
  "An event against a component's state machine: its keyword, whether it is
   one of Datastar's own, what the machine steps from, and the :from-state
   stamped on what it returns. Pure: running the machine is the controller's."
  (:require
   [clojure.string :as str]
   [taia.ds.datastar.domain.ctx :as ctx]
   [hyperfiddle.rcf :refer [tests]]
   [spy.core :as spy]))

(defn event-keyword
  "The machine's keyword for an event name: upper-cased (`increment` → `:INCREMENT`)."
  [event-name]
  (keyword (str/upper-case (name event-name))))

(tests
 "event-keyword: upper-cased, as a keyword"
 (event-keyword "increment") := :INCREMENT
 (event-keyword "save_edit") := :SAVE_EDIT
 (event-keyword "RENDERER.LOADED") := :RENDERER.LOADED)

(defn internal-event?
  "Datastar's own events (RENDERER.*, INSTALLHOOK.*), sent by the client-side
   library: no transition."
  [event-name]
  (let [n (name (event-keyword event-name))]
    (or (str/starts-with? n "RENDERER.")
        (str/starts-with? n "INSTALLHOOK."))))

(tests
 "internal-event?: Datastar's RENDERER.* / INSTALLHOOK.*, in any case"
 (internal-event? "renderer.loaded") := true
 (internal-event? "INSTALLHOOK.READY") := true
 "internal-event?: a component's own event is not"
 (internal-event? "increment") := false)

(defn machine-input
  "What the state machine steps from for `event` [event-name params] from
   `ctx`: the ctx with its state as keywords (signals send it as a string), and
   the event with its upper-cased keyword."
  [ctx [event-name params]]
  {:ctx   (update ctx :state ctx/coerce-state)
   :event [(event-keyword event-name) params]})

(defn with-from-state
  "`ctx` stamped with :from-state: the state `initial-ctx` (the ctx the event
   started from) was in, as keywords."
  [ctx initial-ctx]
  (assoc ctx :from-state (ctx/coerce-state (:state initial-ctx))))

;;; Tests — machine-input / with-from-state: coercing the state is
;;; ctx/coerce-state's work (tested in its ns), so here it is a spy.

(tests
 "machine-input: the ctx's state coerced, everything else kept; the event
  upper-cased, its params kept"
 (with-redefs [ctx/coerce-state (spy/spy (constantly :idle))]
   (machine-input {:state "idle" :memory {:n 1}} ["go" {:x 1}])
   := {:ctx {:state :idle :memory {:n 1}} :event [:GO {:x 1}]}
   (spy/called-once-with? ctx/coerce-state "idle") := true)

 "with-from-state: the initial ctx's state, coerced, as :from-state"
 (with-redefs [ctx/coerce-state (spy/spy (constantly :idle))]
   (with-from-state {:state :done :memory {}} {:state "idle"})
   := {:state :done :memory {} :from-state :idle}
   (spy/called-once-with? ctx/coerce-state "idle") := true))
