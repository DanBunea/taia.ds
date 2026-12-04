(ns taia.ds.datastar.use-cases.process-event.controller
  "The `:controller` proc of a component's flow: the state machine, one step
   at a time.

   An event from the flow's in-chan (an in-port) starts from the ctx
   `domain.ctx` builds (the client's signals, or the machine's initial state
   for a server event); an event back from the `:invoke` proc (`:from-invoke`)
   steps on from the ctx it carries. Each step is taia.state-machines'
   (`taia.state-machines.flow/machine-transform`): entering a state with an
   :invoke sends it on `:to-invoke`; the step goes to the view on `:to-view`
   when it is the last — or every step, in an `:async?` flow (a connected
   component's). Nothing is kept between events: the ctx travels in the
   messages."
  (:require
   [clojure.core.async.flow :as a.flow]
   [taia.ds.datastar.domain.ctx :as ctx]
   [taia.ds.datastar.domain.event :as event]
   [taia.ds.datastar.use-cases.process-event.common :as common]
   [taia.ds.logging.interface :as log]
   [taia.state-machines.flow :as sm.flow]
   [hyperfiddle.rcf :refer [tests]]
   [spy.core :as spy]))

;;; Tracing hook for the state machine's actions (at :debug). An invoke's :src
;;; is traced by the :invoke proc (process-event.invoke).

(defn- trace-opts
  "The state machine's `:action-trace-fn`, when tracing at :debug."
  []
  (when (log/trace-enabled? :debug (log/log-level))
    {:action-trace-fn (fn [_action-id action-fn & args]
                        (log/trace (keyword (str "action/" (common/fn-name action-fn))) [] (apply action-fn args)))}))

(tests
 "trace-opts: below :debug there is no hook"
 (with-redefs [log/log-level (constantly :info)]
   (trace-opts) := nil)

 "trace-opts: at :debug the action hook is there"
 (with-redefs [log/log-level (constantly :debug)]
   (-> (trace-opts)
       keys
       set)
   := #{:action-trace-fn})

 "trace-opts: the action hook applies the action fn to its args, and returns what it returns"
 (with-redefs [log/log-level (constantly :debug)]
   (-> (trace-opts)
       :action-trace-fn
       (apply [:an-action (fn [ctx params] (assoc ctx :got params)) {:a 1} {:x 2}]))
   := {:a 1 :got {:x 2}})

 "trace-opts: an action that throws — the exception goes through the hook unchanged"
 (with-redefs [log/log-level (constantly :debug)]
   (try ((:action-trace-fn (trace-opts)) :an-action (fn [_ _] (throw (ex-info "action failed" {}))) {} {})
        :no-throw
        (catch clojure.lang.ExceptionInfo e (ex-message e))))
 := "action failed")

;;; The proc

;; A step message carries two events and two ctxs. The machine's own keys,
;; :event and :ctx, change with every step: [:SAVE {}], then [:on-done …]. The
;; view renders from what the client sent, so `start-event` also keeps the event
;; as it came in, ::client-event ["save" {}], and the ctx it started from,
;; ::started-from; both ride along unchanged.

(defn- ->view
  "A step out of the machine (`taia.state-machines.flow`'s :out message) as
   the view's message, {:event :initial-ctx :ctx}: the client's event, the ctx
   it started from, and the new ctx with :from-state and its removal nils.
   One that carries an :error becomes an error message."
  [{:keys [ctx error mulog-ctx] ::keys [client-event started-from] :as step-msg}]
  (if error
    (common/error error step-msg)
    (common/with-reply {:event       client-event
                        :initial-ctx started-from
                        :ctx         (->> (event/with-from-state ctx started-from)
                                          (ctx/with-removal-nils started-from))
                        :mulog-ctx   mulog-ctx}
      step-msg)))

(defn- run-step
  "One step of `msg` through the machine: what goes to the view and to the
   invoke."
  [{:keys [machine-var async?]} {[event-name] :event :keys [ctx] :as msg}]
  (let [[_ outputs] (log/trace-when (log/trace-enabled? :verbose (log/log-level))
                                    (keyword (str "step-from" (:state ctx) "-" event-name))
                                    []
                                    (sm.flow/machine-transform
                                     {:machine @machine-var       ; the var: REPL redefs are picked up
                                      :opts    (assoc (or (trace-opts) {}) :state-key :state :async? (boolean async?))}
                                     nil                          ; the in-port: machine-transform does not look at it
                                     msg))]
    (cond-> {}
      (:out outputs)       (assoc :to-view (mapv ->view (:out outputs)))
      (:to-invoke outputs) (assoc :to-invoke (:to-invoke outputs)))))

(defn- start-event
  "An event from the in-chan: the ctx it starts from — the client's signals (a
   click) or the machine's initial state (a server event, which brings what it
   needs as its params) — then its first step. Datastar's own events are not
   run: the view gets the ctx as it came."
  [{:keys [machine-var component-name component-id] :as state}
   {[event-name :as ev] :event :keys [signals request-ctx mulog-ctx] :as msg}]
  (let [initial (ctx/initial-ctx request-ctx signals component-id component-name (:initial @machine-var))]
    (if (event/internal-event? event-name)
      {:to-view [(common/with-reply {:event ev :initial-ctx initial :ctx initial :mulog-ctx mulog-ctx} msg)]}
      (let [{machine-ctx :ctx machine-event :event} (event/machine-input initial ev)]
        (run-step state (assoc msg
                               :ctx machine-ctx :event machine-event
                               ::client-event ev ::started-from initial))))))

(defn- handle
  "What the controller sends for one message: from the in-chan, a new event;
   from the invoke (`:from-invoke`), the next step. Under the sender's trace.
   A step that throws becomes an error message for the view."
  [state in msg]
  (log/with-context (or (:mulog-ctx msg) {})
    (try
      (if (= :from-invoke in)
        (run-step state msg)
        (start-event state msg))
      (catch Throwable e
        {:to-view [(common/error e msg)]}))))

;;; Tests — handle: messages through a real machine (taia.state-machines'
;;; machine-transform is a pure step); what it returns is the outputs. Each
;;; test writes out the machine it needs; handle only derefs :machine-var, so
;;; an atom stands in for the var.

(tests
 "a click: the ctx starts from the client's signals and the action runs; the
  view gets the event, the ctx it started from and the new one"
 (handle {:machine-var    (atom {:id :c :initial :displayed
                                 :states {:displayed {:on {:INCREMENT {:actions (fn [ctx _] (update-in ctx [:memory :count] inc))}}}}})
          :component-name :c
          :component-id   "c1"}
         :in-chan
         {:event       ["increment" {}]
          :signals     {:count 1 :state "displayed"}
          :request-ctx {:logged-user {:user/id "u1"}}})
 := {:to-view [{:event       ["increment" {}]
                :initial-ctx {:state "displayed" :memory {:count 1} :component-id "c1" :component-route :c
                              :logged-user {:user/id "u1"}}
                :ctx         {:state :displayed :memory {:count 2} :from-state :displayed
                              :component-id "c1" :component-route :c :logged-user {:user/id "u1"}}
                :mulog-ctx   nil}]}

 "a server event (no request, no signals): it starts from the machine's
  initial state, and what it needs comes as its params"
 (-> (handle {:machine-var    (atom {:id :c :initial :displayed
                                     :states {:displayed {:on {:SET {:target  :set
                                                                     :actions (fn [ctx {:keys [count]}] (assoc ctx :count count))}}}
                                              :set       {}}})
              :component-name :c
              :component-id   "c1"}
             :in-chan
             {:event ["set" {:count 42}]})
     :to-view first :ctx)
 := {:state :set :memory {} :count 42 :from-state :displayed
     :component-id "c1" :component-route :c :logged-user nil}

 "nothing is kept: a key an earlier event's action added is not there for the next one"
 (-> (handle {:machine-var    (atom {:id :c :initial :displayed
                                     :states {:displayed {:on {:INCREMENT {:actions (fn [ctx _] (update-in ctx [:memory :count] inc))}}}}})
              :component-name :c
              :component-id   "c1"}
             :in-chan
             {:event ["increment" {}] :signals {:count 1 :state "displayed"} :request-ctx {}})
     :to-view first :ctx (contains? :count))
 := false

 "a memory key the action removed goes to the view as nil, so the client deletes it"
 (-> (handle {:machine-var    (atom {:id :c :initial :displayed
                                     :states {:displayed {:on {:CLEAR {:actions (fn [ctx _] (update ctx :memory dissoc :stale))}}}}})
              :component-name :c
              :component-id   "c1"}
             :in-chan
             {:event ["clear" {}] :signals {:stale "x" :keep 1} :request-ctx {}})
     :to-view first :ctx :memory)
 := {:keep 1 :stale nil}

 "a Datastar event (RENDERER.*): not run, the view gets the ctx as it came"
 (-> (handle {:machine-var    (atom {:id :c :initial :displayed :states {:displayed {}}})
              :component-name :c
              :component-id   "c1"}
             :in-chan
             {:event ["RENDERER.LOADED" {}] :signals {:state "displayed" :n 1}})
     :to-view first (select-keys [:event :ctx]))
 := {:event ["RENDERER.LOADED" {}]
     :ctx   {:state "displayed" :memory {:n 1} :component-id "c1" :component-route :c :logged-user nil}})

(tests
 ;; a def: the reply is checked by identity
 (def ^:private reply (promise))

 "the :reply and the trace ride along to the view"
 (-> (handle {:machine-var    (atom {:id :c :initial :displayed
                                     :states {:displayed {:on {:INCREMENT {:actions (fn [ctx _] (update-in ctx [:memory :count] inc))}}}}})
              :component-name :c
              :component-id   "c1"}
             :in-chan
             {:event ["increment" {}] :signals {:count 0} :request-ctx {} :reply reply :mulog-ctx {:t 1}})
     :to-view first (select-keys [:reply :mulog-ctx]))
 := {:reply reply :mulog-ctx {:t 1}}

 "an action that throws: the view gets an error carrying the reply"
 (-> (handle {:machine-var    (atom {:id :c :initial :displayed
                                     :states {:displayed {:on {:FAIL {:actions (fn [_ _] (throw (ex-info "action failed" {})))}}}}})
              :component-name :c
              :component-id   "c1"}
             :in-chan
             {:event ["fail" {}] :reply reply})
     :to-view first (update ::common/error ex-message))
 := {::common/error "action failed" :mulog-ctx nil :reply reply})

(tests
 ;; defs: the reply is checked by identity; `saving` / `back` carry one step's
 ;; output into the next
 (def ^:private reply (promise))

 "entering a state with an :invoke: nothing for the view yet; the invoke goes
  out with the ctx, the client's event and the reply"
 (def ^:private saving
   (handle {:machine-var    (atom {:id :c :initial :displayed
                                   :states {:displayed {:on {:SAVE {:target :saving}}}
                                            :saving    {:invoke {:src     (fn [_] {:id 7})
                                                                 :on-done {:target  :saved
                                                                           :actions (fn [ctx {:keys [id]}] (assoc-in ctx [:memory :id] id))}}}
                                            :saved     {}}})
            :component-name :c
            :component-id   "c1"}
           :in-chan
           {:event ["save" {}] :signals {:state "displayed"} :reply reply}))
 (keys saving) := [:to-invoke]
 (-> saving :to-invoke first (select-keys [:invoke :reply ::client-event]) (update :invoke (comp fn? :src)))
 := {:invoke true :reply reply ::client-event ["save" {}]}
 (-> saving :to-invoke first :ctx :state) := :saving

 "the invoke's event back (:from-invoke): the next step from the ctx it carries,
  the last — the view gets it, with the client's event"
 (def ^:private back (-> saving :to-invoke first (dissoc :invoke) (assoc :event [:on-done {:id 7}])))
 (-> (handle {:machine-var    (atom {:id :c :initial :displayed
                                     :states {:displayed {:on {:SAVE {:target :saving}}}
                                              :saving    {:invoke {:src     (fn [_] {:id 7})
                                                                   :on-done {:target  :saved
                                                                             :actions (fn [ctx {:keys [id]}] (assoc-in ctx [:memory :id] id))}}}
                                              :saved     {}}})
              :component-name :c
              :component-id   "c1"}
             :from-invoke
             back)
     :to-view first (select-keys [:event :ctx :reply]))
 := {:event ["save" {}]
     :ctx   {:state :saved :memory {:id 7} :from-state :displayed
             :component-id "c1" :component-route :c :logged-user nil}
     :reply reply}

 "the invoke's :error back: the view gets an error message"
 (-> (handle {:machine-var    (atom {:id :c :initial :displayed :states {:displayed {} :saving {}}})
              :component-name :c
              :component-id   "c1"}
             :from-invoke
             (assoc back :error (Exception. "down")))
     :to-view first (update ::common/error ex-message) (select-keys [::common/error :reply]))
 := {::common/error "down" :reply reply})

(tests
 "an :async? flow: the step into :saving goes to the view too, next to the invoke"
 (let [out (handle {:machine-var    (atom {:id :c :initial :displayed
                                           :states {:displayed {:on {:SAVE {:target :saving}}}
                                                    :saving    {:invoke {:src (fn [_] {:id 7})}}}})
                    :component-name :c
                    :component-id   "c1"
                    :async?         true}
                   :in-chan
                   {:event ["save" {}] :signals {:state "displayed"}})]
   (set (keys out)) := #{:to-view :to-invoke}
   (-> out :to-view first :ctx :state) := :saving))

(tests
 "traced (:verbose): the step is traced, and the result is the same"
 (with-redefs [log/log-level (constantly :verbose)]
   (-> (handle {:machine-var    (atom {:id :c :initial :displayed
                                       :states {:displayed {:on {:INCREMENT {:actions (fn [ctx _] (update-in ctx [:memory :count] inc))}}}}})
                :component-name :c
                :component-id   "c1"}
               :in-chan
               {:event ["increment" {}] :signals {:count 1 :state "displayed"} :request-ctx {}})
       :to-view first :ctx)
   := {:state :displayed :memory {:count 2} :from-state :displayed
       :component-id "c1" :component-route :c :logged-user nil})

 "traced (:verbose), an action that throws: the view gets the error"
 (with-redefs [log/log-level (constantly :verbose)]
   (-> (handle {:machine-var    (atom {:id :c :initial :displayed
                                       :states {:displayed {:on {:FAIL {:actions (fn [_ _] (throw (ex-info "action failed" {})))}}}}})
                :component-name :c
                :component-id   "c1"}
               :in-chan
               {:event ["fail" {}]})
       :to-view first (update ::common/error ex-message)))
 := {::common/error "action failed" :mulog-ctx nil}

 "traced (:debug): the step gets the action hook, :state-key :state and :async?"
 (with-redefs [log/log-level             (constantly :debug)
               sm.flow/machine-transform (spy/spy sm.flow/machine-transform)]
   (handle {:machine-var    (atom {:id :c :initial :displayed
                                   :states {:displayed {:on {:INCREMENT {:actions (fn [ctx _] (update-in ctx [:memory :count] inc))}}}}})
            :component-name :c
            :component-id   "c1"
            :async?         true}
           :in-chan
           {:event ["increment" {}] :signals {:count 1} :request-ctx {}})
   (-> (spy/first-call sm.flow/machine-transform) first :opts (update :action-trace-fn fn?))
   := {:action-trace-fn true :state-key :state :async? true}))

(defn step
  "Step fn of the `:controller` proc (see `clojure.core.async.flow/process`).
   It keeps no state between events."
  ([] {:params   {:machine-var    "the controller's `machine` var"
                  :component-name "the component's name (its route)"
                  :component-id   "the instance id"
                  :in-chan        "external channel events arrive on"
                  :async?         "every step to the view (a connected component's flow), or only the last"}
       :ins      {:from-invoke "{:ctx :event …}: the event an invoke raised, back from the :invoke proc"}
       :outs     {:to-view   "{:event :initial-ctx :ctx}, for the view"
                  :to-invoke "{:ctx :invoke …}, for the :invoke proc"}
       :workload :io})                  ; actions may block (an HTTP call, say)
  ([{:keys [in-chan] :as args}]
   (-> args
       (dissoc :in-chan)
       (assoc ::a.flow/in-ports {:in-chan in-chan})))
  ([state _transition] state)
  ([state in msg]
   (if (nil? msg)                       ; in-chan closed
     [state nil]
     [state (handle state in msg)])))

(def proc
  "The proc launcher. Built once (a launcher is stateless until started) from
   the `step` var, so a REPL redef reaches flows started afterwards."
  (a.flow/process #'step))

;;; Tests — step: its four arities. The transform's work is handle's (tested
;;; above), so here it is a spy.

(tests
 (def ^:private any-machine {:id :any})
 (def ^:private in-ch (clojure.core.async/chan))

 "describe (0): its params, its in, its two outs, an :io workload"
 (-> (step)
     (update :params (comp set keys))
     (update :ins (comp set keys))
     (update :outs (comp set keys)))
 := {:params   #{:machine-var :component-name :component-id :in-chan :async?}
     :ins      #{:from-invoke}
     :outs     #{:to-view :to-invoke}
     :workload :io}

 "init (1): the in-chan becomes an in-port"
 (step {:machine-var #'any-machine :component-name :c :component-id "c1" :in-chan in-ch})
 := {:machine-var #'any-machine :component-name :c :component-id "c1" ::a.flow/in-ports {:in-chan in-ch}}

 "transition (2): resume / pause / stop leave the state as it is"
 (-> {:machine-var #'any-machine ::a.flow/in-ports {:in-chan in-ch}}
     (step ::a.flow/resume))
 := {:machine-var #'any-machine ::a.flow/in-ports {:in-chan in-ch}}
 (-> {:machine-var #'any-machine ::a.flow/in-ports {:in-chan in-ch}}
     (step ::a.flow/stop))
 := {:machine-var #'any-machine ::a.flow/in-ports {:in-chan in-ch}}

 "transform (3): hands the state, the input and the message to handle and
  sends what it returns; the state is unchanged"
 (with-redefs [handle (spy/spy (constantly {:to-view [{:for :view}]}))]
   (-> {:machine-var #'any-machine}
       (step :from-invoke {:event [:on-done {}]}))
   := [{:machine-var #'any-machine} {:to-view [{:for :view}]}]
   (spy/called-once-with? handle {:machine-var #'any-machine} :from-invoke {:event [:on-done {}]})
   := true)

 "transform (3), the in-chan closed (nil): handle is not called, nothing
  goes out, the state is unchanged"
 (with-redefs [handle (spy/spy)]
   (-> {:machine-var #'any-machine}
       (step :in-chan nil))
   := [{:machine-var #'any-machine} nil]
   (spy/not-called? handle) := true))
