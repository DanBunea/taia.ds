(ns taia.ds.datastar.use-cases.process-event.invoke
  "The `:invoke` proc of a component's flow: the :src of a state the
   controller's step entered (an HTTP call, a save, …), off the controller.

   It is taia.state-machines' invoke step (`taia.state-machines.flow/invoke-step`):
   it takes {:ctx :invoke …} on `:from-machine`, runs the :src on the ctx
   without its `:state`, and sends the message back on `:to-machine` with the
   event it raised ([:on-done result] / [:on-error ex-data]) — or the `:error`,
   when the :src threw something other than an ex-info. Every other key rides
   along. Here each :src runs under the sender's trace (`:mulog-ctx`), and is
   traced at :debug (`around-invoke`)."
  (:require
   [clojure.core.async.flow :as a.flow]
   [taia.ds.datastar.use-cases.process-event.common :as common]
   [taia.ds.logging.interface :as log]
   [taia.state-machines.flow :as sm.flow]
   [hyperfiddle.rcf :refer [tests]]))

(defn around-invoke
  "Runs an invoke's :src (`run`) under the message's trace; at :debug, traced
   as invoke/<src's name>."
  [{:keys [mulog-ctx invoke]} run]
  (log/with-context (or mulog-ctx {})
    (if (log/trace-enabled? :debug (log/log-level))
      (log/trace (keyword (str "invoke/" (common/fn-name (:src invoke)))) [] (run))
      (run))))

(def proc
  "The proc launcher: taia.state-machines' invoke step, from its var."
  (a.flow/process #'sm.flow/invoke-step))

(def args
  "The proc's args: the state lives under :state; each :src runs through
   `around-invoke` (the var: REPL redefs are picked up)."
  {:opts          {:state-key :state}
   :around-invoke #'around-invoke})

;;; Tests — around-invoke. with-context and trace are macros: what `run`
;;; sees of the mulog context tells what it ran under.

(tests
 (def ^:private src (fn [_] :ok))

 "around-invoke: below :debug, the :src runs under the message's trace, no span of its own"
 (with-redefs [log/log-level (constantly :info)]
   (let [seen (around-invoke {:mulog-ctx {::t 1} :invoke {:src src}} log/local-context)]
     (::t seen) := 1
     (contains? seen :mulog/parent-trace) := false))

 "around-invoke: at :debug, it runs inside a span (invoke/<src's name>), under the message's trace"
 (with-redefs [log/log-level (constantly :debug)]
   (let [seen (around-invoke {:mulog-ctx {::t 1} :invoke {:src src}} log/local-context)]
     (::t seen) := 1
     (contains? seen :mulog/parent-trace) := true))

 "around-invoke: what run returns is the result"
 (around-invoke {:invoke {:src src}} (constantly [:on-done :ok])) := [:on-done :ok]

 "around-invoke: no trace in the message → it runs all the same"
 (with-redefs [log/log-level (constantly :debug)]
   (around-invoke {:invoke {:src src}} (constantly [:on-done :ok])) := [:on-done :ok]))
