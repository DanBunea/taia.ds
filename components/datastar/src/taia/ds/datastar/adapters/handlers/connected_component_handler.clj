(ns taia.ds.datastar.adapters.handlers.connected-component-handler
  "Handler for establishing persistent SSE connections to component instances.
   Manages a `!connections` atom that tracks, per (component-id, user-id), the
   open SSE stream AND the component flow (`taia.ds.datastar.use-cases.process-event`)
   that lives as long as it.

   One route, any method and any event:
   /ds/nds-connect/<component>/<component-id>/<event>. Every request opens a
   connection: a new flow starts, the request's event runs through it, and its
   render is sent down the stream. The flow is registered with the stream under
   (component-id, user), replacing (and stopping) whatever was there, so a
   reconnect or a reload simply takes over. The registered flow is what
   `send-event!` puts server events on; their renders are pushed down the open
   stream. Browser events after the open belong on /ds/nds/… (one-shot): a
   request on the connect path would open a connection of its own.
   The flow keeps nothing between events."
  (:require
   [taia.ds.logging.interface :as log]
   [taia.ds.datastar.use-cases.process-event :as process-event]
   [taia.ds.datastar.use-cases.process-event.common :as common]
   [taia.ds.datastar.adapters.handlers.request :as request]
   [taia.ds.datastar.adapters.handlers.discovery :as discovery]
   [taia.ds.datastar.adapters.handlers.observer :as observer]
   [taia.ds.datastar.adapters.handlers.response :refer [send-effect!]]
   [starfederation.datastar.clojure.adapter.ring :refer [->sse-response on-open on-close]]
   [starfederation.datastar.clojure.api :as d*]
   [starfederation.datastar.clojure.api.sse :as sse]
   [dev.onionpancakes.chassis.compiler :as hc]
   [dev.onionpancakes.chassis.core :as h]
   [clojure.core.async :refer [chan close! <!! put! offer! poll!]]
   [hyperfiddle.rcf :refer [tests]]
   [spy.core :as spy]))

;; {component-id {user-id {:sse-gen sse-gen :flow component-flow}}}
;; :flow is nil for a stream registered without one (tests, legacy callers).
(def !connections (atom {}))

(defn- sse-gen-of
  "The sse-gen registered under (component-id, user-id), or nil."
  [component-id user-id]
  (get-in @!connections [component-id user-id :sse-gen]))

(defn- stop-flow-of!
  "Stops the flow of a registry entry, if it has one."
  [{:keys [flow]}]
  (when flow
    (process-event/stop-flow! flow)))

(tests
 "sse-gen-of: the sse-gen registered under (component-id, user-id)"
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse-1 :flow nil}}})
 (sse-gen-of "cid-1" "u1") := ::sse-1

 "sse-gen-of: nil when nothing is registered there"
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse-1 :flow nil}}})
 (sse-gen-of "cid-1" "u2") := nil
 (reset! !connections {})

 "stop-flow-of!: an entry with a flow → its flow is stopped"
 (with-redefs [process-event/stop-flow! (spy/spy (constantly ::stopped))]
   (stop-flow-of! {:sse-gen ::sse-1 :flow ::flow}) := ::stopped
   (spy/called-once-with? process-event/stop-flow! ::flow) := true)

 "stop-flow-of!: an entry without a flow → nothing to stop"
 (with-redefs [process-event/stop-flow! (spy/spy)]
   (stop-flow-of! {:sse-gen ::sse-1 :flow nil}) := nil
   (spy/not-called? process-event/stop-flow!) := true))

;; Channel for pushing UI updates after the initial SSE response.
;; Message format: [component-id user-id [[:patch/:broadcast [:div ...] opts] ...]]
(def !ui-chan (chan 100))

;;; Per-user write channels
;; Each user gets a dedicated channel + virtual thread for SSE writes.
;; This ensures: (1) writes to different users never block each other,
;; (2) writes to the same user are ordered, (3) slow clients only stall
;; themselves. The queue is per USER, shared by all that user's streams (every
;; component-id they have open): one stream stuck in a socket write holds back
;; the writes of every other stream of that user.
;; {user-id {:chan channel :thread Thread}}
(def !user-chans (atom {}))

(def user-write-buffer
  "How many writes may wait for one user. One burst of pushes — a streamed
   answer patches once per token, a list row's render several times — reaches
   100+ writes in a few ms. A healthy client drains such a burst in
   milliseconds; a full queue means the user's consumer is behind, usually
   blocked in a write on a half-dead socket (the stream's lock is held for the
   whole write, up to the server's idle timeout)."
  1024)

(defn- start-user-consumer!
  "Starts a virtual thread that drains a per-user write channel.
   Each message is a (fn [] ...) thunk that performs blocking SSE I/O.
   Stops when the channel is closed and drained."
  [user-id ch]
  (Thread/startVirtualThread
   (fn []
     (loop []
       (when-let [write-fn (<!! ch)]
         (try
           (write-fn)
           (catch Throwable e
             (log/trace ::user-write-error
                        [:user-id user-id
                         :error (.getMessage e)]
                        nil)))
         (recur))))))

(tests
 "start-user-consumer!: runs the channel's write thunks in order, keeps going
  after one throws, and ends when the channel closes"
 (def ^:private consumer-ch (chan 10))
 (def ^:private consumed (spy/spy))
 (put! consumer-ch #(consumed 1))
 (put! consumer-ch #(throw (ex-info "Broken pipe" {})))
 (put! consumer-ch #(consumed 2))
 (close! consumer-ch)
 (def ^:private consumer (start-user-consumer! "u1" consumer-ch))
 (.join ^Thread consumer 1000)
 (.isAlive ^Thread consumer) := false
 (spy/calls consumed) := [[1] [2]])

(defn- ensure-user-chan!
  "Returns the channel for a user-id, creating one (with its consumer thread) if needed."
  [user-id]
  (or (get-in @!user-chans [user-id :chan])
      (let [ch (chan user-write-buffer)
            updated (swap! !user-chans
                           (fn [m]
                             (if (get-in m [user-id :chan])
                               m
                               (assoc m user-id {:chan ch}))))
            winner (get-in updated [user-id :chan])]
        (if (identical? winner ch)
          (let [t (start-user-consumer! user-id ch)]
            ;; only onto THIS chan's entry: it may already have been dropped
            ;; (an overflow) or replaced meanwhile
            (swap! !user-chans (fn [m]
                                 (if (identical? (get-in m [user-id :chan]) ch)
                                   (assoc-in m [user-id :thread] t)
                                   m)))
            ch)
          (do (close! ch)
              winner)))))

(defn- drop-user-chan!
  "Removes the user's entry if its channel is still `ch`, then closes `ch` and
   discards what it still holds: its consumer finishes the write it is in (if
   any) and stops, and the thunks it held never run. Returns true when `ch`
   was the user's channel."
  [user-id ch]
  (let [[old _new] (swap-vals! !user-chans
                               (fn [m]
                                 (if (identical? (get-in m [user-id :chan]) ch)
                                   (dissoc m user-id)
                                   m)))]
    (when (identical? (get-in old [user-id :chan]) ch)
      (close! ch)
      (while (some? (poll! ch)))
      true)))

(defn- destroy-user-chan!
  "Closes, empties and removes the channel for a user-id."
  [user-id]
  (when-let [ch (get-in @!user-chans [user-id :chan])]
    (drop-user-chan! user-id ch)))

(defn- user-has-connections?
  "Returns true if the user has at least one SSE connection across any component-id."
  [user-id connections-map]
  (some (fn [[_cid user-map]] (contains? user-map user-id))
        connections-map))

(defn- user-streams
  "The user's registered streams, [[component-id sse-gen] …]."
  [user-id connections-map]
  (for [[cid user-map] connections-map
        :let [sse-gen (get-in user-map [user-id :sse-gen])]
        :when sse-gen]
    [cid sse-gen]))

(defn- current-stream?
  "Is sse-gen still the registered stream for (component-id, user-id)? A
   stream leaves the registry on close, on a failed write and when its user's
   queue overflowed; a reconnect replaces it."
  [component-id user-id sse-gen]
  (identical? (sse-gen-of component-id user-id) sse-gen))

(tests
 "user-streams: every stream the user has registered, one per component-id"
 (set (user-streams "user-a" {"cid-1" {"user-a" {:sse-gen ::sse-1} "user-b" {:sse-gen ::sse-b}}
                              "cid-2" {"user-a" {:sse-gen ::sse-2}}
                              "cid-3" {"user-b" {:sse-gen ::sse-b3}}}))
 := #{["cid-1" ::sse-1] ["cid-2" ::sse-2]}

 "user-streams: none registered → empty"
 (user-streams "user-a" {"cid-1" {"user-b" {:sse-gen ::sse-b}}}) := []

 "current-stream?: true while sse-gen is the registered stream"
 (reset! !connections {"cid-1" {"user-a" {:sse-gen ::sse-1 :flow nil}}})
 (current-stream? "cid-1" "user-a" ::sse-1) := true

 "current-stream?: false for a stream a reconnect replaced, or none registered"
 (reset! !connections {"cid-1" {"user-a" {:sse-gen ::sse-new :flow nil}}})
 (current-stream? "cid-1" "user-a" ::sse-old) := false
 (current-stream? "cid-2" "user-a" ::sse-new) := false
 (reset! !connections {}))

(tests
 "ensure-user-chan!: the first call creates the user's channel and starts its
  consumer on it"
 (reset! !user-chans {})
 (with-redefs [start-user-consumer! (spy/spy (constantly ::consumer-thread))]
   (def ^:private created-ch (ensure-user-chan! "user-a"))
   @!user-chans := {"user-a" {:chan created-ch :thread ::consumer-thread}}
   (spy/called-once-with? start-user-consumer! "user-a" created-ch) := true)
 (reset! !user-chans {})

 "ensure-user-chan! is idempotent — the user's existing channel, no second consumer"
 (reset! !user-chans {"user-a" {:chan ::existing-ch :thread ::consumer-thread}})
 (with-redefs [start-user-consumer! (spy/spy)]
   (ensure-user-chan! "user-a") := ::existing-ch
   (spy/not-called? start-user-consumer!) := true)
 (reset! !user-chans {})

 "ensure-user-chan! creates different channels for different users"
 (reset! !user-chans {})
 (with-redefs [start-user-consumer! (spy/spy)]
   (identical? (ensure-user-chan! "user-a") (ensure-user-chan! "user-b")) := false)
 (reset! !user-chans {})

 "ensure-user-chan!: an entry without a channel (a consumer thread recorded
  after its channel was dropped) gets a new channel, not nil"
 (reset! !user-chans {"user-a" {:thread ::late-thread}})
 (with-redefs [start-user-consumer! (spy/spy (constantly ::consumer-thread))]
   (def ^:private recreated-ch (ensure-user-chan! "user-a"))
   (some? recreated-ch) := true
   @!user-chans := {"user-a" {:chan recreated-ch :thread ::consumer-thread}})
 (reset! !user-chans {})

 "ensure-user-chan!: the consumer thread is recorded only on its own channel's
  entry — a channel that replaced it meanwhile keeps its entry as it is"
 (reset! !user-chans {})
 (with-redefs [start-user-consumer! (fn [user-id _ch]
                                      (reset! !user-chans {user-id {:chan ::newer-ch}})
                                      ::consumer-thread)]
   (ensure-user-chan! "user-a"))
 @!user-chans := {"user-a" {:chan ::newer-ch}}
 (reset! !user-chans {})

 "destroy-user-chan!: closes the user's channel and forgets it"
 (def ^:private doomed-ch (chan 1))
 (reset! !user-chans {"user-a" {:chan doomed-ch} "user-b" {:chan ::other-ch}})
 (destroy-user-chan! "user-a")
 @!user-chans := {"user-b" {:chan ::other-ch}}
 (<!! doomed-ch) := nil

 "destroy-user-chan!: the writes still waiting in the channel are discarded"
 (def ^:private loaded-ch (chan 2))
 (put! loaded-ch ::waiting-write)
 (reset! !user-chans {"user-a" {:chan loaded-ch}})
 (destroy-user-chan! "user-a") := true
 (poll! loaded-ch) := nil

 "drop-user-chan!: the user's channel is still `ch` → removed, closed and
  emptied; true"
 (def ^:private dropped-ch (chan 2))
 (put! dropped-ch ::waiting-write)
 (reset! !user-chans {"user-a" {:chan dropped-ch} "user-b" {:chan ::other-ch}})
 (drop-user-chan! "user-a" dropped-ch) := true
 @!user-chans := {"user-b" {:chan ::other-ch}}
 (poll! dropped-ch) := nil
 (offer! dropped-ch ::later-write) := false

 "drop-user-chan!: the user has another channel by now → nothing changes; nil"
 (def ^:private replaced-ch (chan 1))
 (reset! !user-chans {"user-a" {:chan ::fresh-ch}})
 (drop-user-chan! "user-a" replaced-ch) := nil
 @!user-chans := {"user-a" {:chan ::fresh-ch}}
 (offer! replaced-ch ::write) := true

 "destroy-user-chan!: no channel for the user → a no-op"
 (reset! !user-chans {"user-b" {:chan ::other-ch}})
 (destroy-user-chan! "user-a") := nil
 @!user-chans := {"user-b" {:chan ::other-ch}}
 (reset! !user-chans {})

 "user-has-connections?: truthy when the user has a stream under any component-id"
 (user-has-connections? "user-a" {"cid-1" {"user-b" {}} "cid-2" {"user-a" {}}}) := true

 "user-has-connections?: nil when the user has none"
 (user-has-connections? "user-a" {"cid-1" {"user-b" {}} "cid-2" {}}) := nil)

(defn- remove-connection-if-current!
  "Removes the (component-id, user-id) registry entry only if it still points
   at sse-gen, and stops that entry's flow. A client reconnect re-registers
   under the same key, so a late close/write-failure of the OLD stream must
   not evict (or stop the flow of) the NEW live one. Whoever removes the entry
   stops its flow — a stale-write drop as much as an on-close — so a flow
   never outlives its registry entry.
   Returns true when the entry was removed."
  [component-id user-id sse-gen]
  (let [[old _new] (swap-vals! !connections
                               (fn [m]
                                 (if (identical? (get-in m [component-id user-id :sse-gen]) sse-gen)
                                   (update m component-id dissoc user-id)
                                   m)))
        entry      (get-in old [component-id user-id])
        removed?   (identical? (:sse-gen entry) sse-gen)]
    (when removed?
      (stop-flow-of! entry))
    removed?))

(tests
 "remove-connection-if-current!: the entry still points at sse-gen → it is
  removed and its flow stopped"
 (reset! !connections {"cid-1" {"user-a" {:sse-gen ::sse-new :flow ::flow-new}
                                "user-b" {:sse-gen ::sse-b :flow nil}}})
 (with-redefs [stop-flow-of! (spy/spy)]
   (remove-connection-if-current! "cid-1" "user-a" ::sse-new) := true
   @!connections := {"cid-1" {"user-b" {:sse-gen ::sse-b :flow nil}}}
   (spy/called-once-with? stop-flow-of! {:sse-gen ::sse-new :flow ::flow-new}) := true)

 "reconnect race: a late close (or failed write) of the OLD stream must not
  evict the NEW one, nor stop its flow. Safari churns SSE connections (tab
  suspension, HTTP/3); the client reconnects under the same (component-id,
  user-id) key BEFORE Jetty notices the old socket died and fires its on-close."
 (reset! !connections {"cid-1" {"user-a" {:sse-gen ::sse-new :flow ::flow-new}
                                "user-b" {:sse-gen ::sse-b :flow nil}}})
 (with-redefs [stop-flow-of! (spy/spy)]
   (remove-connection-if-current! "cid-1" "user-a" ::sse-old) := false
   @!connections := {"cid-1" {"user-a" {:sse-gen ::sse-new :flow ::flow-new}
                              "user-b" {:sse-gen ::sse-b :flow nil}}}
   (spy/not-called? stop-flow-of!) := true)
 (reset! !connections {}))

(defn- start-virtual!
  "Runs f on a virtual thread of its own. A seam: the tests run f inline."
  [f]
  (Thread/startVirtualThread f))

(defn- close-quietly!
  "Closes sse-gen. A close that throws (the socket is already gone) is traced
   as `failed-event`, never thrown."
  [failed-event component-id user-id sse-gen]
  (try
    (d*/close-sse! sse-gen)
    nil
    (catch Throwable e
      (log/trace failed-event
                 [:component-id component-id :user-id user-id :error (.getMessage e)]
                 nil))))

(tests
 "close-quietly!: closes the stream"
 (with-redefs [d*/close-sse! (spy/spy)]
   (close-quietly! ::close-failed "cid-1" "u1" ::sse-1) := nil
   (spy/called-once-with? d*/close-sse! ::sse-1) := true)

 "close-quietly!: a close that throws is traced, never thrown"
 (with-redefs [d*/close-sse! (fn [_] (throw (ex-info "Broken pipe" {})))]
   (close-quietly! ::close-failed "cid-1" "u1" ::sse-1) := nil))

(defn- await-true
  "Test helper: polls `pred` every 5 ms for up to `ms`; its last value."
  [pred ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (or (pred)
          (if (< (System/currentTimeMillis) deadline)
            (do (Thread/sleep 5) (recur))
            (pred))))))

(defn- close-stale-stream!
  "A stream that lost writes is out of step with the server: removes its
   registry entry (stopping its flow) and closes it, so the client sees its
   fetch end and reconnects instead of sitting on an open, silent stream.
   Identity-guarded: a stream that is no longer registered is left alone — a
   reconnect that replaced it has already superseded (and closed) it, and a
   closed one has nothing to close.
   The close runs on a virtual thread of its own, never the caller's (a flow's
   drain, the ui-loop, the heartbeat): closing takes the stream's lock, which a
   write blocked on a half-dead socket holds until the socket times out.
   Returns true when sse-gen was still registered (and is now being closed)."
  [component-id user-id sse-gen]
  (when (remove-connection-if-current! component-id user-id sse-gen)
    (start-virtual! #(close-quietly! ::stale-stream-close-failed component-id user-id sse-gen))
    true))

(tests
 "close-stale-stream!: the entry is removed (identity-guarded) and the stream
  closed, on a thread of its own; true"
 (with-redefs [remove-connection-if-current! (spy/spy (constantly true))
               start-virtual!                (spy/spy (fn [f] (f)))
               close-quietly!                (spy/spy)]
   (close-stale-stream! "cid-1" "u1" ::sse-1) := true
   (spy/called-once-with? remove-connection-if-current! "cid-1" "u1" ::sse-1) := true
   (spy/called-once? start-virtual!) := true
   (spy/called-once-with? close-quietly! ::stale-stream-close-failed "cid-1" "u1" ::sse-1) := true)

 "close-stale-stream!: a stream that is no longer registered (replaced, or
  already closed) is neither unregistered nor closed; nil"
 (with-redefs [remove-connection-if-current! (spy/spy (constantly false))
               start-virtual!                (spy/spy (fn [f] (f)))
               close-quietly!                (spy/spy)]
   (close-stale-stream! "cid-1" "u1" ::sse-old) := nil
   (spy/not-called? start-virtual!) := true
   (spy/not-called? close-quietly!) := true)

 "close-stale-stream!: the close never runs on the caller's thread — it returns
  while the close is still blocked on the stream's lock"
 (def ^:private close-gate (promise))
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse-1 :flow nil}}})
 (with-redefs [d*/close-sse! (spy/spy (fn [_] @close-gate))]
   (deref (future (close-stale-stream! "cid-1" "u1" ::sse-1)) 2000 ::blocked) := true
   (await-true #(spy/called? d*/close-sse!) 2000) := true
   (realized? close-gate) := false
   (deliver close-gate :released))
 @!connections := {"cid-1" {}}
 (reset! !connections {}))

(def slow-write-threshold-ms
  "A context-less write (heartbeat) slower than this, or one that waited longer
   than this in the queue, is reported as its own `::sse-write-slow` span so it
   reaches Tempo without tracing every 15 s heartbeat."
  1000)

(defn- report-slow-write!
  "Emits the `::sse-write-slow` span (a defn, not inline, so tests can observe it)."
  [component-id user-id queue-wait-ms write-ms]
  (log/trace ::sse-write-slow
             [:component-id component-id
              :user-id user-id
              :queue-wait-ms queue-wait-ms
              :write-ms write-ms]
             nil))

(defn- traced-write
  "Wraps a write thunk so the socket write is visible in Tempo.

   Why: SSE writes for one user are serialized on one virtual thread, so a
   write blocked on a half-dead stream (Safari over HTTP/3 on prod) delays
   every later write for that user — and nothing measured it. The span carries
   both the write's own duration and how long the thunk sat in the queue.

   Writes enqueued from inside a trace (agent turn pushes) nest under that
   trace via the captured mulog context; context-less writes (heartbeats) only
   emit a span when they are slow, so Tempo is not flooded."
  [component-id user-id write-fn]
  (let [ctx         (log/local-context)
        enqueued-at (System/currentTimeMillis)]
    (fn []
      (let [queue-wait-ms (- (System/currentTimeMillis) enqueued-at)]
        (if (:mulog/root-trace ctx)
          (log/with-context ctx
            (log/trace ::sse-write
                       [:component-id component-id
                        :user-id user-id
                        :queue-wait-ms queue-wait-ms]
                       (write-fn)))
          (let [started (System/currentTimeMillis)]
            (try
              (write-fn)
              (finally
                (let [elapsed (- (System/currentTimeMillis) started)]
                  (when (or (> elapsed slow-write-threshold-ms)
                            (> queue-wait-ms slow-write-threshold-ms))
                    (report-slow-write! component-id user-id queue-wait-ms elapsed)))))))))))

(tests
 "traced-write: a write enqueued INSIDE a trace runs under that trace (the
  captured mulog context is re-established on the consumer thread); the
  thunk's result is preserved"
 (with-redefs [log/local-context (constantly {:mulog/root-trace :root-1 :turn "t1"})]
   ;; the write answers with the :turn of the context it ran under
   (def ^:private in-trace-write (spy/spy (fn [] (:turn (com.brunobonacci.mulog/local-context)))))
   ((traced-write "cid-1" "u1" in-trace-write)) := "t1"
   (spy/called-once? in-trace-write) := true)

 "traced-write: a context-less FAST write reports nothing"
 (with-redefs [log/local-context  (constantly {})
               report-slow-write! (spy/spy)]
   ((traced-write "cid-1" "u1" (constantly :fast))) := :fast
   (spy/not-called? report-slow-write!) := true)

 "traced-write: a context-less SLOW write reports ::sse-write-slow with the
  elapsed write time"
 (with-redefs [log/local-context       (constantly {})
               report-slow-write!      (spy/spy)
               slow-write-threshold-ms 0]
   ((traced-write "cid-1" "u1" (fn [] (Thread/sleep 5) :slow))) := :slow
   ;; [cid uid queue-wait-ms write-ms]
   (spy/calls report-slow-write!) := [["cid-1" "u1" _ _]]
   (-> report-slow-write!
       spy/last-call
       (nth 3)
       (>= 5))
   := true))

(defn- report-queue-full!
  "Emits the `::user-write-queue-full` span: the user's queue overflowed and
   `streams-closed` of their streams were closed (a defn, not inline, so tests
   can observe it)."
  [component-id user-id streams-closed]
  (log/trace ::user-write-queue-full
             [:component-id component-id :user-id user-id :streams-closed streams-closed]
             nil))

(defn- user-queue-overflowed!
  "`full-ch`, the user's write queue, is full: the user's consumer is behind
   (blocked in a write), so EVERY stream of that user registered on it has
   lost writes — not just the one whose write overflowed. Retires the queue
   (closed and emptied: its consumer stops after the write it is in, and the
   writes it held never run), then removes and closes all those streams
   (`close-stale-stream!`: their flows stop, the closes run off-thread) and
   traces `::user-write-queue-full` with how many it closed. A stream that
   registered meanwhile (a reconnect) is not one of them: it gets a FRESH
   queue, never the full one. Only the caller that retires `full-ch` acts; a
   racing overflow on the same queue is a no-op."
  [component-id user-id full-ch]
  (let [behind (vec (user-streams user-id @!connections))]
    (when (drop-user-chan! user-id full-ch)
      (let [closed (reduce (fn [n [cid sse-gen]]
                             (cond-> n (close-stale-stream! cid user-id sse-gen) inc))
                           0
                           behind)]
        (report-queue-full! component-id user-id closed))
      (when (user-has-connections? user-id @!connections)
        (ensure-user-chan! user-id))
      nil)))

(tests
 "user-queue-overflowed!: the full queue is retired, every stream of that user
  (under any component-id) is closed as stale, other users' are not; the
  queue-full event counts the streams it closed"
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse-1} "u2" {:sse-gen ::sse-2}}
                       "cid-2" {"u1" {:sse-gen ::sse-1b}}})
 (with-redefs [drop-user-chan!       (spy/spy (constantly true))
               close-stale-stream!   (spy/spy (fn [cid _ _] (= "cid-1" cid)))
               user-has-connections? (constantly false)
               ensure-user-chan!     (spy/spy)
               report-queue-full!    (spy/spy)]
   (user-queue-overflowed! "cid-1" "u1" ::full-ch) := nil
   (spy/called-once-with? drop-user-chan! "u1" ::full-ch) := true
   (set (spy/calls close-stale-stream!)) := #{["cid-1" "u1" ::sse-1] ["cid-2" "u1" ::sse-1b]}
   (spy/calls report-queue-full!) := [["cid-1" "u1" 1]]
   (spy/not-called? ensure-user-chan!) := true)

 "user-queue-overflowed!: the user still has a stream after it (one that
  registered meanwhile) → a fresh queue for it"
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse-1}}})
 (with-redefs [drop-user-chan!       (spy/spy (constantly true))
               close-stale-stream!   (spy/spy (constantly true))
               user-has-connections? (constantly true)
               ensure-user-chan!     (spy/spy)
               report-queue-full!    (spy/spy)]
   (user-queue-overflowed! "cid-1" "u1" ::full-ch)
   (spy/called-once-with? ensure-user-chan! "u1") := true)

 "user-queue-overflowed!: another overflow already retired that queue →
  nothing is closed, nothing traced, no queue made"
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse-1}}})
 (with-redefs [drop-user-chan!     (spy/spy (constantly nil))
               close-stale-stream! (spy/spy)
               ensure-user-chan!   (spy/spy)
               report-queue-full!  (spy/spy)]
   (user-queue-overflowed! "cid-1" "u1" ::full-ch) := nil
   (spy/not-called? close-stale-stream!) := true
   (spy/not-called? report-queue-full!) := true
   (spy/not-called? ensure-user-chan!) := true)
 (reset! !connections {}))

(defn- enqueue-write!
  "Enqueues a write thunk onto the user's queue (created if missing,
   `user-write-buffer` deep) — only while sse-gen is the registered stream for
   (component-id, user-id). The queued thunk checks that again before it runs,
   so a write for a stream that has since closed, failed, been replaced or
   overflowed renders nothing. A full queue drops the write and retires the
   queue with ALL the user's streams (`user-queue-overflowed!`), so every one
   of them reconnects and re-renders instead of waiting on a stream that will
   never get the rest. Never blocks the caller."
  [component-id user-id sse-gen write-fn]
  (when (current-stream? component-id user-id sse-gen)
    (let [ch     (ensure-user-chan! user-id)
          traced (traced-write component-id user-id write-fn)]
      (when-not (offer! ch (fn []
                             (when (current-stream? component-id user-id sse-gen)
                               (traced))))
        (user-queue-overflowed! component-id user-id ch)))))

(tests
 "enqueue-write!: the registered stream's write, traced, goes onto the user's
  queue (ensured)"
 (def ^:private write-thunk (fn [] :written))
 (def ^:private roomy-ch (chan 1))
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse-1 :flow nil}}})
 (with-redefs [ensure-user-chan!      (spy/spy (constantly roomy-ch))
               traced-write           (spy/spy (constantly (fn [] ::traced-written)))
               user-queue-overflowed! (spy/spy)]
   (enqueue-write! "cid-1" "u1" ::sse-1 write-thunk) := nil
   (spy/called-once-with? ensure-user-chan! "u1") := true
   (spy/called-once-with? traced-write "cid-1" "u1" write-thunk) := true
   (spy/not-called? user-queue-overflowed!) := true)
 ((poll! roomy-ch)) := ::traced-written

 "enqueue-write!: the queued write checks the registry when it runs — the
  stream closed meanwhile → nothing is written"
 (def ^:private late-traced (spy/spy))
 (def ^:private late-ch (chan 1))
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse-1 :flow nil}}})
 (with-redefs [ensure-user-chan! (constantly late-ch)
               traced-write      (constantly late-traced)]
   (enqueue-write! "cid-1" "u1" ::sse-1 write-thunk))
 (reset! !connections {})
 ((poll! late-ch)) := nil
 (spy/not-called? late-traced) := true

 "enqueue-write!: sse-gen is not the registered stream (replaced, closed) →
  nothing is queued, no queue is made"
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse-new :flow nil}}})
 (with-redefs [ensure-user-chan! (spy/spy)
               traced-write      (spy/spy)]
   (enqueue-write! "cid-1" "u1" ::sse-old write-thunk) := nil
   (spy/not-called? ensure-user-chan!) := true
   (spy/not-called? traced-write) := true)

 "enqueue-write!: the user's queue is full → the write is dropped and the
  queue overflows (user-queue-overflowed! with that queue)"
 (def ^:private full-ch (chan 1))
 (put! full-ch ::earlier-write)
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse-1 :flow nil}}})
 (with-redefs [ensure-user-chan!      (constantly full-ch)
               user-queue-overflowed! (spy/spy)]
   (enqueue-write! "cid-1" "u1" ::sse-1 write-thunk)
   (spy/called-once-with? user-queue-overflowed! "cid-1" "u1" full-ch) := true)
 (poll! full-ch) := ::earlier-write
 (poll! full-ch) := nil

 "enqueue-write!: a burst of 300 writes fits a user-write-buffer queue with no
  consumer draining it → nothing is closed, the entry stays registered"
 (reset! !user-chans {"u1" {:chan (chan user-write-buffer)}})
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse-1 :flow nil}}})
 (with-redefs [d*/close-sse! (spy/spy)]
   (dotimes [_ 300] (enqueue-write! "cid-1" "u1" ::sse-1 write-thunk))
   (spy/not-called? d*/close-sse!) := true
   @!connections := {"cid-1" {"u1" {:sse-gen ::sse-1 :flow nil}}})
 (reset! !user-chans {})
 (reset! !connections {}))

(def superseded-event
  "The SSE event a replaced stream gets just before the server closes it.
   Datastar forwards any `datastar…` event to `document` as a `datastar-fetch`
   whose type is the event name (its own plugins ignore names they don't know);
   sse-reconnect.js reads this one as \"another connection took this one over\"
   and does not reconnect the element until its tab gets the user's attention
   again. Without it, two tabs of the same user on the same component-id would
   take the connection from each other every couple of seconds."
  "datastar-nds-superseded")

(defn- supersede-stream!
  "Tells a replaced stream it was superseded, then closes it. Without the close
   the stream stays open, unregistered — no pushes, no heartbeat — until the
   server's idle timeout; if that ends it with an error, Datastar retries it
   with its old URL and takes the registry slot back. A cleanly closed stream is
   never retried.
   On a virtual thread of its own, never the caller's (the new stream's
   on-open) nor the user's write queue: a write to a half-dead socket holds the
   generator's lock until the socket times out. A send or close that throws (the
   socket is already gone) is swallowed; the close is attempted either way."
  [component-id user-id sse-gen]
  (start-virtual!
   (fn []
     (try
       (sse/send-event! sse-gen superseded-event ["reason superseded"])
       (catch Throwable e
         (log/trace ::superseded-send-failed
                    [:component-id component-id :user-id user-id :error (.getMessage e)]
                    nil)))
     (close-quietly! ::superseded-close-failed component-id user-id sse-gen))))

(tests
 "supersede-stream!: the stream gets the superseded event, then is closed — on
  a thread of its own"
 (def ^:private !order (atom []))
 (with-redefs [start-virtual!  (spy/spy (fn [f] (f)))
               sse/send-event! (spy/spy (fn [_ event _] (swap! !order conj event)))
               d*/close-sse!   (spy/spy (fn [_] (swap! !order conj :closed)))]
   (reset! !order [])
   (supersede-stream! "cid-1" "u1" ::sse-old)
   (spy/called-once? start-virtual!) := true
   (spy/called-once-with? sse/send-event! ::sse-old "datastar-nds-superseded" ["reason superseded"]) := true
   (spy/called-once-with? d*/close-sse! ::sse-old) := true
   @!order := ["datastar-nds-superseded" :closed])

 "supersede-stream!: a send that throws (the socket is gone) still closes the
  stream"
 (with-redefs [start-virtual!  (fn [f] (f))
               sse/send-event! (spy/spy (fn [& _] (throw (ex-info "Broken pipe" {}))))
               d*/close-sse!   (spy/spy)]
   (supersede-stream! "cid-1" "u1" ::sse-old)
   (spy/called-once-with? d*/close-sse! ::sse-old) := true)

 "supersede-stream!: a close that throws is swallowed"
 (with-redefs [start-virtual!  (fn [f] (f))
               sse/send-event! (spy/spy)
               d*/close-sse!   (spy/spy (fn [_] (throw (ex-info "Broken pipe" {}))))]
   (supersede-stream! "cid-1" "u1" ::sse-old) := nil))

(defn register-connection!
  "Registers sse-gen (and its component flow, when given) under
   (component-id, user-id). A reconnect replaces the previous entry: the
   replaced entry's flow is stopped here, since its stream's late on-close
   will no longer match the registry, and its stream — when it is another one
   — is superseded (told, then closed: `supersede-stream!`)."
  ([component component-id sse-gen logged-user]
   (register-connection! component component-id sse-gen logged-user nil))
  ([_component component-id sse-gen logged-user component-flow]
   (let [user-id (:user/id logged-user)
         [old _] (swap-vals! !connections assoc-in [component-id user-id]
                             {:sse-gen sse-gen :flow component-flow})
         prior   (get-in old [component-id user-id])]
     ;; after registering: an overflow retiring the user's queue meanwhile
     ;; then sees this stream and leaves it a fresh queue
     (ensure-user-chan! user-id)
     (when (and prior (not (identical? (:flow prior) component-flow)))
       (stop-flow-of! prior))
     (when (and prior (not (identical? (:sse-gen prior) sse-gen)))
       (supersede-stream! component-id user-id (:sse-gen prior)))
     nil)))

(tests
 "register-connection!: a first connect registers the stream and its flow, and
  ensures the user's write channel"
 (reset! !connections {})
 (with-redefs [ensure-user-chan! (spy/spy)
               stop-flow-of!     (spy/spy)
               supersede-stream! (spy/spy)]
   (register-connection! :comp "cid-1" ::sse-a {:user/id "user-a"} ::flow-a) := nil
   @!connections := {"cid-1" {"user-a" {:sse-gen ::sse-a :flow ::flow-a}}}
   (spy/called-once-with? ensure-user-chan! "user-a") := true
   (spy/not-called? stop-flow-of!) := true
   (spy/not-called? supersede-stream!) := true)

 "register-connection!: without a flow (4 args) the entry's :flow is nil"
 (reset! !connections {})
 (with-redefs [ensure-user-chan! (spy/spy)
               stop-flow-of!     (spy/spy)
               supersede-stream! (spy/spy)]
   (register-connection! :comp "cid-1" ::sse-a {:user/id "user-a"}) := nil
   @!connections := {"cid-1" {"user-a" {:sse-gen ::sse-a :flow nil}}})

 "register-connection!: a reconnect (a new stream under the same key) replaces
  the entry, stops the replaced entry's flow and supersedes its stream"
 (reset! !connections {"cid-1" {"user-a" {:sse-gen ::sse-old :flow ::flow-old}}})
 (with-redefs [ensure-user-chan! (spy/spy)
               stop-flow-of!     (spy/spy)
               supersede-stream! (spy/spy)]
   (register-connection! :comp "cid-1" ::sse-new {:user/id "user-a"} ::flow-new) := nil
   @!connections := {"cid-1" {"user-a" {:sse-gen ::sse-new :flow ::flow-new}}}
   (spy/called-once-with? stop-flow-of! {:sse-gen ::sse-old :flow ::flow-old}) := true
   (spy/called-once-with? supersede-stream! "cid-1" "user-a" ::sse-old) := true)

 "register-connection!: re-registered with the same flow → that flow keeps
  running; the other stream is still superseded"
 (reset! !connections {"cid-1" {"user-a" {:sse-gen ::sse-old :flow ::flow-a}}})
 (with-redefs [ensure-user-chan! (spy/spy)
               stop-flow-of!     (spy/spy)
               supersede-stream! (spy/spy)]
   (register-connection! :comp "cid-1" ::sse-new {:user/id "user-a"} ::flow-a) := nil
   (spy/not-called? stop-flow-of!) := true
   (spy/called-once-with? supersede-stream! "cid-1" "user-a" ::sse-old) := true)

 "register-connection!: the same stream registered again → nothing to supersede"
 (reset! !connections {"cid-1" {"user-a" {:sse-gen ::sse-a :flow ::flow-old}}})
 (with-redefs [ensure-user-chan! (spy/spy)
               stop-flow-of!     (spy/spy)
               supersede-stream! (spy/spy)]
   (register-connection! :comp "cid-1" ::sse-a {:user/id "user-a"} ::flow-new) := nil
   (spy/not-called? supersede-stream!) := true)
 (reset! !connections {}))

(defn unregister-connection!
  "A stream's on-close: removes its entry (identity-guarded, stopping its
   flow) and, once the user has no stream left, their write queue — also when
   an overflow already removed this stream, so the fresh queue it may have
   left behind does not outlive the user's last stream."
  [_component component-id sse-gen logged-user]
  (let [user-id (:user/id logged-user)]
    (remove-connection-if-current! component-id user-id sse-gen)
    (when-not (user-has-connections? user-id @!connections)
      (destroy-user-chan! user-id))
    nil))

(tests
 "register-connection!: a first connect registers the stream and its flow, and
  ensures the user's write channel"
 (reset! !connections {})
 (with-redefs [ensure-user-chan! (spy/spy)
               stop-flow-of!     (spy/spy)]
   (register-connection! :comp "cid-1" ::sse-a {:user/id "user-a"} ::flow-a) := nil
   @!connections := {"cid-1" {"user-a" {:sse-gen ::sse-a :flow ::flow-a}}}
   (spy/called-once-with? ensure-user-chan! "user-a") := true
   (spy/not-called? stop-flow-of!) := true)

 "register-connection!: without a flow (4 args) the entry's :flow is nil"
 (reset! !connections {})
 (with-redefs [ensure-user-chan! (spy/spy)
               stop-flow-of!     (spy/spy)]
   (register-connection! :comp "cid-1" ::sse-a {:user/id "user-a"}) := nil
   @!connections := {"cid-1" {"user-a" {:sse-gen ::sse-a :flow nil}}})

 "register-connection!: a reconnect (a new stream under the same key) replaces
  the entry and stops the replaced entry's flow"
 (reset! !connections {"cid-1" {"user-a" {:sse-gen ::sse-old :flow ::flow-old}}})
 (with-redefs [ensure-user-chan! (spy/spy)
               stop-flow-of!     (spy/spy)]
   (register-connection! :comp "cid-1" ::sse-new {:user/id "user-a"} ::flow-new) := nil
   @!connections := {"cid-1" {"user-a" {:sse-gen ::sse-new :flow ::flow-new}}}
   (spy/called-once-with? stop-flow-of! {:sse-gen ::sse-old :flow ::flow-old}) := true)

 "register-connection!: re-registered with the same flow → that flow keeps running"
 (reset! !connections {"cid-1" {"user-a" {:sse-gen ::sse-old :flow ::flow-a}}})
 (with-redefs [ensure-user-chan! (spy/spy)
               stop-flow-of!     (spy/spy)]
   (register-connection! :comp "cid-1" ::sse-new {:user/id "user-a"} ::flow-a) := nil
   (spy/not-called? stop-flow-of!) := true)
 (reset! !connections {}))

(tests
 "unregister-connection!: the user's current stream, their last one → the entry
  is removed and the user's write channel destroyed"
 (reset! !connections {"cid-1" {"user-b" {:sse-gen ::sse-b}}})
 (with-redefs [remove-connection-if-current! (spy/spy (constantly true))
               user-has-connections?         (spy/spy (constantly false))
               destroy-user-chan!            (spy/spy)]
   (unregister-connection! :comp "cid-1" ::sse-a {:user/id "user-a"}) := nil
   (spy/called-once-with? remove-connection-if-current! "cid-1" "user-a" ::sse-a) := true
   (spy/called-once-with? user-has-connections? "user-a" {"cid-1" {"user-b" {:sse-gen ::sse-b}}}) := true
   (spy/called-once-with? destroy-user-chan! "user-a") := true)

 "unregister-connection!: the user still has a stream under another
  component-id → the write channel is kept alive"
 (reset! !connections {"cid-1" {"user-b" {:sse-gen ::sse-b}}})
 (with-redefs [remove-connection-if-current! (spy/spy (constantly true))
               user-has-connections?         (spy/spy (constantly true))
               destroy-user-chan!            (spy/spy)]
   (unregister-connection! :comp "cid-1" ::sse-a {:user/id "user-a"}) := nil
   (spy/not-called? destroy-user-chan!) := true)

 "unregister-connection!: a stale stream (the old one's late on-close after a
  reconnect) removes nothing, and the user still has the new one → the user's
  write channel survives"
 (reset! !connections {"cid-1" {"user-a" {:sse-gen ::sse-new}}})
 (with-redefs [remove-connection-if-current! (spy/spy (constantly false))
               destroy-user-chan!            (spy/spy)]
   (unregister-connection! :comp "cid-1" ::sse-old {:user/id "user-a"}) := nil
   (spy/called-once-with? remove-connection-if-current! "cid-1" "user-a" ::sse-old) := true
   (spy/not-called? destroy-user-chan!) := true)

 "unregister-connection!: a stream an overflow already removed closes, and the
  user has no stream left → the fresh queue the overflow left is destroyed"
 (reset! !connections {"cid-1" {}})
 (with-redefs [remove-connection-if-current! (spy/spy (constantly false))
               destroy-user-chan!            (spy/spy)]
   (unregister-connection! :comp "cid-1" ::sse-overflowed {:user/id "user-a"}) := nil
   (spy/called-once-with? destroy-user-chan! "user-a") := true)
 (reset! !connections {}))

;;; Send infrastructure

(defn- enqueue-patch!
  "Enqueues one patch effect on the target user's write channel. A write that
   fails logs `failed-event` and removes the connection of THAT sse-gen —
   identity-guarded, so a newer registered stream stays in place."
  [failed-event {:keys [component-id user-id sse-gen]} patch]
  (enqueue-write! component-id user-id sse-gen
                  (fn []
                    (try
                      (send-effect! sse-gen patch)
                      (catch Throwable e
                        (log/trace failed-event
                                   [:component-id component-id
                                    :user-id user-id
                                    :error (.getMessage e)]
                                   nil)
                        (remove-connection-if-current! component-id user-id sse-gen))))))

(defn- connected-targets
  "Every stream connected under component-id, as enqueue-patch! targets."
  [component-id]
  (for [[uid entry] (get @!connections component-id)]
    {:component-id component-id :user-id uid :sse-gen (:sse-gen entry)}))

(defn- broadcast-patch!
  "Enqueues one patch effect for every stream connected under component-id."
  [component-id patch]
  (doseq [target (connected-targets component-id)]
    (enqueue-patch! ::broadcast-write-failed target patch)))

(defn broadcast!
  "Sends each `[:broadcast hiccup opts]` effect of `effects` (a component's
   effects list) as a patch to every stream connected under component-id, on
   each user's write queue; any other effect is not this fn's. The one-shot
   path (/ds/nds/…) calls it, so a click can update everyone who has that
   component-id open. Returns nil."
  [component-id effects]
  (doseq [[_ elements options] (filter #(= :broadcast (first %)) effects)]
    (broadcast-patch! component-id [:patch elements (or options {})])))

(tests
 "broadcast!: each :broadcast effect goes, as a patch, to every stream under
  the component-id (the sender's too); other effects and other ids are not
  touched"
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse1} "u2" {:sse-gen ::sse2}}
                       "cid-2" {"u3" {:sse-gen ::sse3}}})
 (with-redefs [enqueue-patch! (spy/spy)]
   (broadcast! "cid-1" [[:patch [:span "mine"] {}]
                        [:broadcast [:div#count "3"] {:d*/selector "#count"}]
                        [:broadcast [:p "no opts"]]
                        [:patch-signals {:n 1} {}]]) := nil
   (set (spy/calls enqueue-patch!))
   := #{[::broadcast-write-failed {:component-id "cid-1" :user-id "u1" :sse-gen ::sse1}
         [:patch [:div#count "3"] {:d*/selector "#count"}]]
        [::broadcast-write-failed {:component-id "cid-1" :user-id "u2" :sse-gen ::sse2}
         [:patch [:div#count "3"] {:d*/selector "#count"}]]
        [::broadcast-write-failed {:component-id "cid-1" :user-id "u1" :sse-gen ::sse1}
         [:patch [:p "no opts"] {}]]
        [::broadcast-write-failed {:component-id "cid-1" :user-id "u2" :sse-gen ::sse2}
         [:patch [:p "no opts"] {}]]}
   (spy/call-count enqueue-patch!) := 4)

 "broadcast!: nobody connected under the component-id → nothing is sent"
 (reset! !connections {"cid-2" {"u3" {:sse-gen ::sse3}}})
 (with-redefs [enqueue-patch! (spy/spy)]
   (broadcast! "cid-1" [[:broadcast [:div] {}]]) := nil
   (spy/not-called? enqueue-patch!) := true)
 (reset! !connections {}))

(defn send-replies!
  "Dispatches a seq of component-responses to a single SSE client.
   Each response is a vector like [:patch elements options].
   Writes are enqueued onto the user's channel for non-blocking delivery.

   Effect types:
   - :patch    — send to this specific user only
   - :broadcast — send to ALL users currently connected under component-id"
  [component-id user-id sse-gen component-responses]
  (doseq [[effect-name elements options :as response] (filter first component-responses)]
    (let [patch [:patch elements (or options {})]]
      (case effect-name
        :patch     (enqueue-patch! ::patch-write-failed
                                   {:component-id component-id :user-id user-id :sse-gen sse-gen}
                                   patch)
        :broadcast (broadcast-patch! component-id patch)
        (log/trace ::unknown-effect
                   [:effect-name effect-name
                    :effect-args (rest response)]
                   nil)))))

(tests
 (defn- run-enqueued-writes!
   "Runs the write thunks an `enqueue-write!` spy received, as the user's
    consumer thread would."
   [enqueue-spy]
   (doseq [[_ _ _ write-fn] (spy/calls enqueue-spy)]
     (write-fn)))

 "send-replies!: a :patch is enqueued on that user's write channel only"
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse1} "u2" {:sse-gen ::sse2}}})
 (with-redefs [enqueue-write! (spy/spy)]
   (send-replies! "cid-1" "u1" ::sse1 [[:patch [:div "hi"] {:d*/selector "#msgs"}]]) := nil
   (spy/calls enqueue-write!) := [["cid-1" "u1" ::sse1 _]])

 "send-replies!: the :patch write sends the elements to that user's stream"
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse1} "u2" {:sse-gen ::sse2}}})
 (with-redefs [enqueue-write! (spy/spy)
               send-effect!   (spy/spy)]
   (send-replies! "cid-1" "u1" ::sse1 [[:patch [:div "hi"] {:d*/selector "#msgs"}]])
   (run-enqueued-writes! enqueue-write!)
   (spy/called-once-with? send-effect! ::sse1 [:patch [:div "hi"] {:d*/selector "#msgs"}]) := true)

 "send-replies!: a :patch write that fails removes the connection of THE
  sse-gen it was written to — identity-guarded, so a failure on a STALE
  sse-gen leaves a newer registered one in place (remove-connection-if-current!)"
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse1} "u2" {:sse-gen ::sse2}}})
 (with-redefs [enqueue-write!                (spy/spy)
               send-effect!                  (fn [_ _] (throw (ex-info "Broken pipe" {})))
               remove-connection-if-current! (spy/spy)]
   (send-replies! "cid-1" "u1" ::sse-old [[:patch [:div "msg"] {}]])
   (run-enqueued-writes! enqueue-write!)
   (spy/called-once-with? remove-connection-if-current! "cid-1" "u1" ::sse-old) := true)

 "send-replies!: a :broadcast is enqueued for every user connected under the
  component-id, each write going to that user's own stream"
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse1} "u2" {:sse-gen ::sse2}}
                       "cid-2" {"u3" {:sse-gen ::sse3}}})
 (with-redefs [enqueue-write! (spy/spy)
               send-effect!   (spy/spy)]
   (send-replies! "cid-1" "u1" ::sse1 [[:broadcast [:div "all"] {}]])
   (run-enqueued-writes! enqueue-write!)
   (->> (spy/calls enqueue-write!)
        (map (fn [[cid uid sse-gen _]] [cid uid sse-gen]))
        set)
   := #{["cid-1" "u1" ::sse1] ["cid-1" "u2" ::sse2]}
   (set (spy/calls send-effect!))
   := #{[::sse1 [:patch [:div "all"] {}]] [::sse2 [:patch [:div "all"] {}]]})
 (reset! !connections {}))

;;; Async UI channel – push updates after the initial SSE response

(defn handle-ui-event
  "Handles a single message from !ui-chan.
   Expects [component-id user-id component-responses mulog-ctx] where
   component-responses is a seq of effect vectors like [[:patch [:div ...] opts]]
   and mulog-ctx (optional) is the caller's mulog context captured by send-ui!,
   re-established here so the per-write `::sse-write` spans nest under the
   caller's trace (the agent turn) instead of being context-less."
  [[component-id user-id component-responses mulog-ctx]]
  (when-let [sse-gen (sse-gen-of component-id user-id)]
    (log/with-context (or mulog-ctx {})
      (send-replies! component-id user-id sse-gen component-responses))))

(defn send-ui!
  "Puts component-responses onto !ui-chan for async delivery to the specific
   SSE client identified by component-id and user-id.
   component-responses is a seq of effect vectors,
   e.g. [[:patch [:div#foo \"hello\"] {:d*/selector \"#foo\"}]].
   The caller's mulog context rides along: the channel hop would otherwise
   drop it and every write would trace as its own root."
  [component-id user-id component-responses]
  (put! !ui-chan [component-id user-id component-responses (log/local-context)]))

(tests
 "handle-ui-event: hands the responses to send-replies! for that user's stream"
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse1} "u2" {:sse-gen ::sse2}}})
 (with-redefs [send-replies! (spy/spy (constantly ::sent))]
   (handle-ui-event ["cid-1" "u1" [[:patch [:div "x"] {}]]]) := ::sent
   (spy/called-once-with? send-replies! "cid-1" "u1" ::sse1 [[:patch [:div "x"] {}]]) := true)

 "handle-ui-event: re-establishes the mulog context send-ui! captured, so
  send-replies! (and the write thunks it enqueues) run inside the caller's
  trace rather than context-less"
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse1} "u2" {:sse-gen ::sse2}}})
 ;; the stub answers with the :turn of the context it was called under
 (with-redefs [send-replies! (spy/spy (fn [& _] (:turn (com.brunobonacci.mulog/local-context))))]
   (handle-ui-event ["cid-1" "u1" [[:patch [:div "x"] {}]] {:mulog/root-trace :root-9 :turn "t9"}]) := "t9"
   (spy/called-once-with? send-replies! "cid-1" "u1" ::sse1 [[:patch [:div "x"] {}]]) := true)

 "handle-ui-event: a legacy 3-element message (no ctx) still works, under an
  empty context"
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse1} "u2" {:sse-gen ::sse2}}})
 (with-redefs [send-replies! (spy/spy (fn [& _] (:turn (com.brunobonacci.mulog/local-context))))]
   (handle-ui-event ["cid-1" "u1" [[:patch [:div "x"] {}]]]) := nil
   (spy/called-once-with? send-replies! "cid-1" "u1" ::sse1 [[:patch [:div "x"] {}]]) := true)

 "handle-ui-event: a no-op when the user has no connection"
 (reset! !connections {})
 (with-redefs [send-replies! (spy/spy)]
   (handle-ui-event ["no-such-cid" "no-such-user" [[:patch [:div] {}]]]) := nil
   (spy/not-called? send-replies!) := true)

 "send-ui!: puts the message on !ui-chan with the caller's mulog context alongside"
 (with-redefs [put!              (spy/spy (constantly true))
               log/local-context (constantly {:mulog/root-trace :root-3})]
   (send-ui! "cid-1" "u1" [[:patch [:div] {}]]) := true
   (spy/called-once-with? put! !ui-chan ["cid-1" "u1" [[:patch [:div] {}]] {:mulog/root-trace :root-3}])
   := true))

(comment

  ;; Push a patch to a specific user:
  (send-ui! "todo-chat-42" "user-123"
            [[:patch
              [:div#chat-messages [:p "New message from AI"]]
              {:d*/selector "#chat-messages"
               :d*/patch-mode :d*/pm-append}]])

  ;; Broadcast a patch to ALL users connected under a component-id
  ;; (use :broadcast effect — handled by send-replies! fan-out):
  (send-ui! "counter-42" "user-123"
            [[:broadcast
              [:div#counter [:span "42"]]
              {:d*/selector "#counter"}]])

  nil)

;;; Response type detection

(defn- component-responses?
  "Returns true if the component returned a list of effects (like chat_simulator2)
   rather than plain hiccup. Effects are a seq of vectors: [[:effect-name ...] ...]."
  [html]
  (and (vector? html) (vector? (first html))))

(defn- send-html-to-sse!
  "Sends pre-computed HTML to a single sse-gen.
   If the html is component-responses (effects), dispatches all effects
   via send-effect!. If plain hiccup, sends directly via d*/patch-elements!."
  [{:keys [sse-gen html]}]
  (if (component-responses? html)
    (doseq [[effect-type :as effect] html]
      (case effect-type
        (:patch :patch-signals :execute-script)
        (send-effect! sse-gen effect)
        (log/trace ::unknown-sse-effect [:effect-type effect-type] nil)))
    (d*/patch-elements! sse-gen (h/html (hc/compile html)) {})))

(tests
 "component-responses?: a vector of effect vectors is an effects list"
 (component-responses? [[:patch [:div] {}]]) := true

 "component-responses?: plain hiccup is not"
 (component-responses? [:div "simple"]) := false

 "send-html-to-sse! dispatches :patch and :patch-signals via send-effect!, in order"
 (with-redefs [send-effect! (spy/spy)]
   (send-html-to-sse!
    {:sse-gen ::mock-sse
     :html [[:patch [:div#foo "hello"] {:d*/selector "#foo"}]
            [:patch-signals {:counter 1} {}]]})
   (spy/calls send-effect!)
   := [[::mock-sse [:patch [:div#foo "hello"] {:d*/selector "#foo"}]]
       [::mock-sse [:patch-signals {:counter 1} {}]]])

 "send-html-to-sse! sends plain hiccup, rendered to HTML, directly via d*/patch-elements!"
 (with-redefs [d*/patch-elements! (spy/spy)
               send-effect!       (spy/spy)]
   (send-html-to-sse!
    {:sse-gen ::mock-sse
     :html [:div "simple"]})
   (spy/called-once-with? d*/patch-elements! ::mock-sse "<div>simple</div>" {}) := true
   (spy/not-called? send-effect!) := true))

;;; The connection's component flow

(defn- handle-flow-render!
  "What the drain loop does with one render from a connection's flow:
   - it carries a `:reply` not yet delivered → delivered to the caller
     waiting on it (the connect's INIT); that caller answers with it, so it is
     NOT pushed down the stream. The flow is `:async?`: an event with an
     invoke renders every step, so only its first answers the caller, and the
     ones after it go down the stream like a server event's;
   - an error (`common/error-of`) without a reply (a server event failed) → logged; the
     flow stays up;
   - otherwise (a server `send-event!`) → enqueued on the user's ordered write
     channel, under the sender's trace."
  [component-id user-id sse-gen {:keys [reply html mulog-ctx] :as render}]
  (cond
    (and reply (deliver reply render))  ; deliver: nil when already delivered
    nil

    (common/error-of render)
    (log/with-context (or mulog-ctx {})
      (log/trace ::flow-event-error
                 [:component-id component-id
                  :user-id user-id
                  :error (ex-message (common/error-of render))]
                 nil))

    :else
    (log/with-context (or mulog-ctx {})
      (enqueue-write! component-id user-id sse-gen
                      (fn []
                        (try
                          (send-html-to-sse! {:sse-gen sse-gen :html html})
                          (catch Throwable e
                            (log/trace ::flow-write-failed
                                       [:component-id component-id
                                        :user-id user-id
                                        :error (.getMessage e)]
                                       nil)
                            (remove-connection-if-current! component-id user-id sse-gen))))))))

(tests
 (defn- run-enqueued-writes!
   "Runs the write thunks an `enqueue-write!` spy received, as the user's
    consumer thread would."
   [enqueue-spy]
   (doseq [[_ _ _ write-fn] (spy/calls enqueue-spy)]
     (write-fn)))
 "handle-flow-render!: a render with a :reply is delivered to the caller
  waiting on it (the connect's INIT) — not pushed down the stream"
 (def ^:private waiting (promise))
 (with-redefs [enqueue-write! (spy/spy)]
   (handle-flow-render! "cid-1" "u1" ::sse1 {:html [:p "2"] :reply waiting})
   (spy/not-called? enqueue-write!) := true)
 (deref waiting 100 ::not-delivered) := {:html [:p "2"] :reply waiting}

 "handle-flow-render!: a later render of the same event (an invoke's step,
  its :reply already delivered) goes down the stream; the reply keeps the first"
 (with-redefs [enqueue-write! (spy/spy)]
   (handle-flow-render! "cid-1" "u1" ::sse1 {:html [:p "3"] :reply waiting})
   (spy/calls enqueue-write!) := [["cid-1" "u1" ::sse1 _]])
 (deref waiting 100 ::not-delivered) := {:html [:p "2"] :reply waiting}

 "handle-flow-render!: an error without a reply (a server event failed) is
  logged; nothing is pushed"
 (with-redefs [enqueue-write! (spy/spy)]
   (handle-flow-render! "cid-1" "u1" ::sse1 (common/error (ex-info "boom" {}) {}))
   (spy/not-called? enqueue-write!) := true)

 "handle-flow-render!: any other render (a server send-event!) is enqueued on
  the user's write channel"
 (with-redefs [enqueue-write! (spy/spy)]
   (handle-flow-render! "cid-1" "u1" ::sse1 {:html [:p "1"]})
   (spy/calls enqueue-write!) := [["cid-1" "u1" ::sse1 _]])

 "handle-flow-render!: that write sends the html down the stream"
 (with-redefs [enqueue-write!    (spy/spy)
               send-html-to-sse! (spy/spy)]
   (handle-flow-render! "cid-1" "u1" ::sse1 {:html [:p "1"]})
   (run-enqueued-writes! enqueue-write!)
   (spy/called-once-with? send-html-to-sse! {:sse-gen ::sse1 :html [:p "1"]}) := true)

 "handle-flow-render!: a write that fails removes that sse-gen's connection"
 (with-redefs [enqueue-write!                (spy/spy)
               send-html-to-sse!             (fn [_] (throw (ex-info "Broken pipe" {})))
               remove-connection-if-current! (spy/spy)]
   (handle-flow-render! "cid-1" "u1" ::sse1 {:html [:p "1"]})
   (run-enqueued-writes! enqueue-write!)
   (spy/called-once-with? remove-connection-if-current! "cid-1" "u1" ::sse1) := true))

(defn- start-drain!
  "The single consumer of a connection flow's out-chan, on a virtual thread.
   Ends when the flow is stopped (its out-chan closes)."
  [component-id user-id sse-gen {:keys [out-chan]}]
  (Thread/startVirtualThread
   (fn []
     (loop []
       (when-some [render (<!! out-chan)]
         (try
           (handle-flow-render! component-id user-id sse-gen render)
           (catch Throwable e
             (log/trace ::flow-drain-error
                        [:component-id component-id :user-id user-id :error (.getMessage e)]
                        nil)))
         (recur))))))

(tests
 "start-drain!: hands every render on the flow's out-chan to
  handle-flow-render!, keeps going after one throws, and ends when the
  out-chan closes (the flow stopped)"
 (def ^:private drained-out (chan 10))
 (put! drained-out {:html :first})
 (put! drained-out {:html :second})
 (close! drained-out)
 (with-redefs [handle-flow-render! (spy/spy (fn [_ _ _ render]
                                              (when (= :first (:html render))
                                                (throw (ex-info "boom" {})))))]
   (def ^:private drain (start-drain! "cid-1" "u1" ::sse1 {:out-chan drained-out}))
   (.join ^Thread drain 1000)
   (.isAlive ^Thread drain) := false
   (spy/calls handle-flow-render!)
   := [["cid-1" "u1" ::sse1 {:html :first}]
       ["cid-1" "u1" ::sse1 {:html :second}]]))

(defn- run-through-flow!
  "Puts the request's event on the connection flow's in-chan with a reply
   promise and waits for its render (see `process-event/await-render`). Returns nil
   when the flow's in-chan is already closed. Takes the flow merged with the
   connection (`connection-of`): the flow's :in-chan, the request's :req
   :component :component-id :event-name."
  [{:keys [in-chan req component component-id event-name]}]
  (let [reply (promise)]
    (when (put! in-chan (assoc (request/->event-msg req component-id event-name) :reply reply))
      (process-event/await-render reply component event-name))))

(tests
 (def ^:private bump-conn
   {:req          {:path-params {:component "cc" :component-id "cc1" :event "bump"}
                   :params      {:logged-user {:user/id "u1"}}}
    :component    :cc
    :component-id "cc1"
    :event-name   "bump"
    :logged-user  {:user/id "u1"}})

 "run-through-flow!: puts the request's event, with a reply promise, on the
  flow's in-chan and waits for its render"
 (def ^:private open-in (chan 1))
 (with-redefs [request/->event-msg        (spy/spy (constantly {:event ["bump" {}]}))
               process-event/await-render (spy/spy (constantly {:html [:p "1"]}))]
   (run-through-flow! (assoc bump-conn :in-chan open-in)) := {:html [:p "1"]}
   (spy/called-once-with? request/->event-msg
                          {:path-params {:component "cc" :component-id "cc1" :event "bump"}
                           :params      {:logged-user {:user/id "u1"}}}
                          "cc1" "bump")
   := true
   (def ^:private queued (clojure.core.async/poll! open-in))
   (dissoc queued :reply) := {:event ["bump" {}]}
   (spy/called-once-with? process-event/await-render (:reply queued) :cc "bump") := true)

 "run-through-flow!: the flow's in-chan is already closed → nil, nothing awaited"
 (def ^:private closed-in (chan 1))
 (close! closed-in)
 (with-redefs [request/->event-msg        (spy/spy (constantly {:event ["bump" {}]}))
               process-event/await-render (spy/spy)]
   (run-through-flow! (assoc bump-conn :in-chan closed-in)) := nil
   (spy/not-called? process-event/await-render) := true))

(defn- open-flow!
  "on-open's work: start the component's long-lived flow, register it with
   the stream, start draining it, then run the connect's event (INIT) through
   it and send that render down the stream. `conn` is the connect request as
   `connection-of` reads it."
  [{:keys [component component-id event-name logged-user] :as conn} sse-gen]
  (let [user-id (:user/id logged-user)
        cf      (process-event/start-flow!
                 (assoc (discovery/resolve-component component nil)
                        :component-name component
                        :component-id component-id
                        :async? true))]
    (log/trace
     ::connection-opened
     [:component component
      :component-id component-id
      :event event-name]
     (register-connection! component component-id sse-gen logged-user cf))
    (start-drain! component-id user-id sse-gen cf)
    (some-> (run-through-flow! (merge cf conn))
            (assoc :sse-gen sse-gen)
            send-html-to-sse!)))

(tests
 (def ^:private init-conn
   {:req          {:params {:logged-user {:user/id "u1"}}}
    :component    :cc
    :component-id "cc1"
    :event-name   "INIT"
    :logged-user  {:user/id "u1"}})
 (def ^:private init-flow {:flow ::flow :in-chan ::in-chan :out-chan ::out-chan})

 "open-flow!: starts the component's flow, registers it with
  the stream, starts draining it, runs the connect's event (INIT) through it
  and sends that render down the stream"
 (with-redefs [discovery/resolve-component (spy/spy (constantly {:machine-var ::machine :component-fn-var ::view}))
               process-event/start-flow!   (spy/spy (constantly init-flow))
               register-connection!        (spy/spy)
               start-drain!                (spy/spy)
               run-through-flow!           (spy/spy (constantly {:html [:p "0"]}))
               send-html-to-sse!           (spy/spy (constantly ::sent))]
   (open-flow! init-conn ::sse-1) := ::sent
   (spy/called-once-with? discovery/resolve-component :cc nil) := true
   (spy/called-once-with? process-event/start-flow!
                          {:machine-var    ::machine
                           :component-fn-var ::view
                           :component-name :cc
                           :component-id   "cc1"
                           :async?         true})
   := true
   (spy/called-once-with? register-connection! :cc "cc1" ::sse-1 {:user/id "u1"} init-flow) := true
   (spy/called-once-with? start-drain! "cc1" "u1" ::sse-1 init-flow) := true
   (spy/called-once-with? run-through-flow! (merge init-flow init-conn)) := true
   (spy/called-once-with? send-html-to-sse! {:html [:p "0"] :sse-gen ::sse-1}) := true)

 "open-flow!: no render for INIT (the flow's in-chan already closed) → nothing
  is sent down the stream"
 (with-redefs [discovery/resolve-component (spy/spy (constantly {:machine-var ::machine :component-fn-var ::view}))
               process-event/start-flow!   (spy/spy (constantly init-flow))
               register-connection!        (spy/spy)
               start-drain!                (spy/spy)
               run-through-flow!           (spy/spy (constantly nil))
               send-html-to-sse!           (spy/spy)]
   (open-flow! init-conn ::sse-1) := nil
   (spy/not-called? send-html-to-sse!) := true))

(defn connections
  "The open streams, as {component-id [user-id …]} — who `send-ui!` and
   `send-event!` can reach right now. For the REPL and diagnostics."
  []
  (into {}
        (keep (fn [[component-id users]]
                (when (seq users) [component-id (vec (keys users))])))
        @!connections))

(tests
 "connections: component-id → the user-ids with an open stream; empty ids dropped"
 (with-redefs [!connections (atom {"cd1" {"alice" {:sse-gen ::a} "bob" {:sse-gen ::b}}
                                   "gone" {}})]
   (-> (connections)
       (update "cd1" sort))
   := {"cd1" ["alice" "bob"]}))

(defn send-event!
  "Puts a server event on the flow of the connection (component-id, user-id):
   it starts from the machine's initial state with `params`, and its render is
   pushed down that connection's stream. The caller's trace rides along. Returns true when
   the event was queued, false when there is no open connection with a flow."
  [component-id user-id event-name params]
  (if-let [{:keys [in-chan]} (get-in @!connections [component-id user-id :flow])]
    (put! in-chan (common/server-event event-name params))
    false))

(tests
 "send-event!: puts the server event on the connection's flow; true when queued"
 (def ^:private event-in (chan 1))
 (reset! !connections {"cc1" {"u1" {:sse-gen ::sse-1 :flow {:in-chan event-in}}}})
 (with-redefs [common/server-event (spy/spy (constantly ::server-event))]
   (send-event! "cc1" "u1" "bump" {:by 1}) := true
   (spy/called-once-with? common/server-event "bump" {:by 1}) := true)
 (clojure.core.async/poll! event-in) := ::server-event

 "send-event!: no open connection (never opened, or closed) → false"
 (reset! !connections {})
 (send-event! "cc1" "u1" "bump" {}) := false

 "send-event!: a connection registered without a flow → false"
 (reset! !connections {"cc1" {"u1" {:sse-gen ::sse-1 :flow nil}}})
 (send-event! "cc1" "u1" "bump" {}) := false

 "send-event!: the flow is stopped (its in-chan closed) → false"
 (def ^:private stopped-in (chan 1))
 (close! stopped-in)
 (reset! !connections {"cc1" {"u1" {:sse-gen ::sse-1 :flow {:in-chan stopped-in}}}})
 (send-event! "cc1" "u1" "bump" {}) := false
 (reset! !connections {}))

;;; The connect path's handler

(defn- connection-of
  "The connect request as the connection it opens: the request itself, the
   component, its id, the event and the logged user."
  [req]
  {:req          req
   :component    (keyword (get-in req [:path-params :component]))
   :component-id (get-in req [:path-params :component-id])
   :event-name   (get-in req [:path-params :event])
   :logged-user  (get-in req [:params :logged-user])})

(tests
 "connection-of: reads the component, id, event and user off the connect request"
 (def ^:private connect-req {:path-params {:component "home.home" :component-id "c1" :event "INIT"}
                             :params      {:logged-user {:user/id "u1"}}})
 (connection-of connect-req)
 := {:req          connect-req
     :component    :home.home
     :component-id "c1"
     :event-name   "INIT"
     :logged-user  {:user/id "u1"}})

(defn handler-connected-component-connect
  "Async Ring handler for /ds/nds-connect/<component>/<component-id>/<event>,
   on any HTTP method and with any event: every request opens a connection.
   It answers with an SSE stream. On open, a new flow for the component starts
   and is registered with the stream under (component-id, user), replacing
   (and stopping the flow of) whatever was registered there; the request's
   event runs through it and its render goes down the stream. On close, the
   connection is unregistered and its flow stopped. The registered flow is
   what `send-event!` sends to — browser events belong on /ds/nds/…"
  [req respond _raise]
  (let [{:keys [component component-id event-name logged-user] :as conn} (connection-of req)
        ;; Observer bookkeeping for this stream: nil until the open is
        ;; reported, then its token — or ::closed if on-close won the race
        ;; against a slow initial render.
        !observed (atom nil)]
    (respond
     (->sse-response
      req
      {;; Defeat proxy response buffering on long-lived streams (nginx/Traefik
       ;; honour X-Accel-Buffering: no). Pairs with the heartbeat loop below.
       :headers {"X-Accel-Buffering" "no"}
       on-open
       (fn [sse-gen]
         (let [started (System/nanoTime)]
           (try
             ;; the initial render is this route's latency (the stream itself
             ;; lives for minutes)
             (observer/observe-event!
              :nds-connect component nil event-name
              #(open-flow! conn sse-gen))
             (finally
               ;; reported AFTER the pipeline so discovery has resolved the
               ;; label; a stream that already closed is opened+closed at once
               (when-let [token (observer/connection-opened! component started)]
                 (when-not (compare-and-set! !observed nil token)
                   (observer/connection-closed! token)))))))

       on-close
       (fn [sse-gen]
         (log/trace
          ::connection-closed
          [:component component
           :component-id component-id]
          (unregister-connection! component component-id sse-gen logged-user))
         (let [[token _] (swap-vals! !observed (constantly ::closed))]
           (when (map? token)
             (observer/connection-closed! token))))}))))

(tests
 (defn- connect-opts
   "Runs the connect handler on req with the SSE adapter stubbed; returns the
    options map it handed to ->sse-response (on-open / on-close inside)."
   [req]
   (with-redefs [->sse-response (fn [_req opts] opts)]
     (handler-connected-component-connect req identity identity)))
 (defn- observe-connect [_route _component _controller _event f] (f))

 "handler-connected-component-connect: answers with an SSE stream that defeats
  proxy response buffering"
 (-> (connect-opts {:path-params {:component "home.home" :component-id "c1" :event "INIT"}
                    :params      {:logged-user {:user/id "u1"}}})
     :headers)
 := {"X-Accel-Buffering" "no"}

 "handler-connected-component-connect: any method and any event open a
  connection — a POSTed `do` as much as a GET's INIT"
 (-> (connect-opts {:request-method :post
                    :path-params    {:component "home.home" :component-id "c1" :event "do"}
                    :params         {:logged-user {:user/id "u1"}}})
     :headers)
 := {"X-Accel-Buffering" "no"}

 "on-open: the initial render (open-flow!) runs inside an :nds-connect event
  observation; the stream is then reported opened, on the component's label"
 (with-redefs [observer/observe-event!     (spy/spy observe-connect)
               open-flow!                  (spy/spy (constantly ::sent))
               observer/connection-opened! (spy/spy (constantly {:component "home.home" :started 0}))
               observer/connection-closed! (spy/spy)]
   ((get (connect-opts {:path-params {:component "home.home" :component-id "c1" :event "INIT"}
                        :params      {:logged-user {:user/id "u1"}}}) on-open) ::sse) := ::sent
   (spy/calls observer/observe-event!) := [[:nds-connect :home.home nil "INIT" _]]
   (spy/called-once-with? open-flow!
                          {:req          {:path-params {:component "home.home" :component-id "c1" :event "INIT"}
                                          :params      {:logged-user {:user/id "u1"}}}
                           :component    :home.home
                           :component-id "c1"
                           :event-name   "INIT"
                           :logged-user  {:user/id "u1"}}
                          ::sse)
   := true
   (spy/calls observer/connection-opened!) := [[:home.home _]]
   (spy/not-called? observer/connection-closed!) := true)

 "on-close: unregisters the stream, and reports it closed with the token it
  was opened under — once, however many times on-close fires"
 (with-redefs [observer/observe-event!     (spy/spy observe-connect)
               open-flow!                  (spy/spy (constantly ::sent))
               unregister-connection!      (spy/spy)
               observer/connection-opened! (spy/spy (constantly {:component "home.home" :started 0}))
               observer/connection-closed! (spy/spy)]
   (def ^:private open-close-opts (connect-opts {:path-params {:component "home.home" :component-id "c1" :event "INIT"}
                                                 :params      {:logged-user {:user/id "u1"}}}))
   ((get open-close-opts on-open) ::sse)
   ((get open-close-opts on-close) ::sse)
   ((get open-close-opts on-close) ::sse)
   (spy/calls unregister-connection!)
   := [[:home.home "c1" ::sse {:user/id "u1"}]
       [:home.home "c1" ::sse {:user/id "u1"}]]
   (spy/called-once-with? observer/connection-closed! {:component "home.home" :started 0}) := true)

 "a stream that closes DURING the initial render is still opened+closed
  exactly once (the gauge never leaks)"
 (def ^:private !race-opts (promise))
 (with-redefs [observer/observe-event!     (spy/spy observe-connect)
               open-flow!                  (fn [& _] ((get @!race-opts on-close) ::sse) ::sent)
               unregister-connection!      (spy/spy)
               observer/connection-opened! (spy/spy (constantly {:component "home.home" :started 0}))
               observer/connection-closed! (spy/spy)]
   (deliver !race-opts (connect-opts {:path-params {:component "home.home" :component-id "c1" :event "INIT"}
                                      :params      {:logged-user {:user/id "u1"}}}))
   ((get @!race-opts on-open) ::sse) := ::sent
   (spy/called-once? observer/connection-opened!) := true
   (spy/called-once-with? observer/connection-closed! {:component "home.home" :started 0}) := true))

(defonce ui-loop-started
  (Thread/startVirtualThread
   (fn []
     (loop []
       (when-let [msg (<!! !ui-chan)]
         (try
           (handle-ui-event msg)
           (catch Throwable e
             (log/trace ::ui-loop-error
                        [:error (.getMessage e)
                         :type (str (type e))
                         :component-id (first msg)]
                        nil)))
         (recur))))))

;;; Heartbeat — keep long-lived SSE connections warm through proxies.
;; A persistent nds-connect stream that sits idle after its initial render can
;; be reaped by an edge proxy (observed Safari-only on prod, which adopts the
;; advertised HTTP/3 alt-svc). We periodically send an inert `patch-signals {}`
;; — a no-op merge on the client — so bytes keep flowing and the proxy keeps
;; the stream open. Well under typical proxy idle timeouts (30–60s).

(def heartbeat-interval-ms 15000)

(defn send-heartbeat!
  "Enqueues an inert keep-alive write to every open connection, reusing the
   per-user write queue + registry/overflow semantics of send-replies!."
  []
  (doseq [[component-id user-map]   @!connections
          [user-id {:keys [sse-gen]}] user-map]
    (enqueue-write! component-id user-id sse-gen
                    (fn []
                      (try
                        (send-effect! sse-gen [:patch-signals {} {}])
                        (catch Throwable e
                          (log/trace ::heartbeat-write-failed
                                     [:component-id component-id
                                      :user-id user-id
                                      :error (.getMessage e)]
                                     nil)
                          (remove-connection-if-current! component-id user-id sse-gen)))))))

(tests
 (defn- run-enqueued-writes!
   "Runs the write thunks an `enqueue-write!` spy received, as the user's
    consumer thread would."
   [enqueue-spy]
   (doseq [[_ _ _ write-fn] (spy/calls enqueue-spy)]
     (write-fn)))

 "send-heartbeat!: one write enqueued per open connection"
 (reset! !connections {"cid-1" {"user-a" {:sse-gen ::sse-a}}
                       "cid-2" {"user-b" {:sse-gen ::sse-b}}})
 (with-redefs [enqueue-write! (spy/spy)]
   (send-heartbeat!) := nil
   ;; each [cid uid sse-gen write-fn]
   (spy/calls enqueue-write!) := [["cid-1" "user-a" ::sse-a _] ["cid-2" "user-b" ::sse-b _]])

 "send-heartbeat!: each write sends an inert empty patch-signals"
 (reset! !connections {"cid-1" {"user-a" {:sse-gen ::sse-a}}
                       "cid-2" {"user-b" {:sse-gen ::sse-b}}})
 (with-redefs [enqueue-write! (spy/spy)
               send-effect!   (spy/spy)]
   (send-heartbeat!)
   (run-enqueued-writes! enqueue-write!)
   (spy/calls send-effect!) := [[::sse-a [:patch-signals {} {}]] [::sse-b [:patch-signals {} {}]]])

 "send-heartbeat!: a heartbeat write that fails removes that stream's connection"
 (reset! !connections {"cid-1" {"user-a" {:sse-gen ::sse-a}}})
 (with-redefs [enqueue-write!                (spy/spy)
               send-effect!                  (fn [_ _] (throw (ex-info "Broken pipe" {})))
               remove-connection-if-current! (spy/spy)]
   (send-heartbeat!)
   (run-enqueued-writes! enqueue-write!)
   (spy/called-once-with? remove-connection-if-current! "cid-1" "user-a" ::sse-a) := true)
 (reset! !connections {}))

(defonce heartbeat-loop-started
  (Thread/startVirtualThread
   (fn []
     (loop []
       (try
         (Thread/sleep heartbeat-interval-ms)
         (send-heartbeat!)
         (catch Throwable e
           (log/trace ::heartbeat-loop-error [:error (.getMessage e)] nil)))
       (recur)))))

;;; Tests — ui-loop resilience

(tests
 "ui-loop continues processing after handle-ui-event throws. (The real loop is
  a defonce reading the def'd !ui-chan, so a ns reload in a live REPL leaves it
  on the old chan: this case drives the same loop shape on a chan of its own.)"
 (def ^:private test-ui-chan (chan 10))
 (def ^:private ui-handler
   (spy/spy (fn [[component-id :as m]]
              (when (= "cid-1" component-id)
                (throw (ex-info "Simulated failure" {})))
              m)))
 (put! test-ui-chan ["cid-1" "u1" [[:patch [:div "fail"] {}]]])
 (put! test-ui-chan ["cid-2" "u2" [[:patch [:div "ok"] {}]]])
 (close! test-ui-chan)
 (def ^:private test-ui-loop
   (Thread/startVirtualThread
    (fn []
      (loop []
        (when-let [msg (<!! test-ui-chan)]
          (try (ui-handler msg) (catch Throwable _e nil))
          (recur))))))
 (.join ^Thread test-ui-loop 1000)
 (spy/calls ui-handler)
 := [[["cid-1" "u1" [[:patch [:div "fail"] {}]]]]
     [["cid-2" "u2" [[:patch [:div "ok"] {}]]]]])

;; The overflow end to end, on real queues: only the SSE close, the flows'
;; stop and the virtual thread are stubbed. Each stubs `send-heartbeat!` too:
;; the real heartbeat thread runs for the whole JVM and would otherwise
;; enqueue onto the fake streams these tests register.
(tests
 "a FULL queue means the user's consumer is behind: EVERY stream of that user
  is unregistered, its flow stopped and the stream closed (the healthy one
  too: it shares the queue and lost writes); other users are untouched; the
  queue is retired (closed and emptied: the write it held never runs) and
  the user has no queue left"
 (def ^:private overflow-ch (chan 1))
 (def ^:private held-write (spy/spy))
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse-1 :flow ::flow-1}
                                "u2" {:sse-gen ::sse-2 :flow ::flow-2}}
                       "cid-2" {"u1" {:sse-gen ::sse-1b :flow ::flow-1b}}})
 (reset! !user-chans {"u1" {:chan overflow-ch}})
 (with-redefs [send-heartbeat!          (constantly nil)
               start-virtual!           (fn [f] (f))
               d*/close-sse!            (spy/spy)
               process-event/stop-flow! (spy/spy)]
   (enqueue-write! "cid-1" "u1" ::sse-1 held-write)
   (enqueue-write! "cid-2" "u1" ::sse-1b (fn [] :overflows))
   (set (map first (spy/calls d*/close-sse!))) := #{::sse-1 ::sse-1b}
   (set (map first (spy/calls process-event/stop-flow!))) := #{::flow-1 ::flow-1b})
 @!connections := {"cid-1" {"u2" {:sse-gen ::sse-2 :flow ::flow-2}} "cid-2" {}}
 (poll! overflow-ch) := nil
 (offer! overflow-ch (fn [])) := false
 (spy/not-called? held-write) := true
 (get @!user-chans "u1") := nil

 "a reconnect after the overflow gets a FRESH queue, never the full one; its
  close leaves the user no queue"
 (with-redefs [send-heartbeat! (constantly nil)]
   (register-connection! :comp "cid-1" ::sse-1-new {:user/id "u1"})
   (def ^:private fresh-ch (get-in @!user-chans ["u1" :chan]))
   (some? fresh-ch) := true
   (identical? fresh-ch overflow-ch) := false
   (unregister-connection! :comp "cid-1" ::sse-1-new {:user/id "u1"}))
 (get @!user-chans "u1") := nil

 "a stream that registered while the queue was full keeps going, on a fresh
  queue: only the streams behind the full one are closed"
 (def ^:private mid-ch (chan 1))
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse-1 :flow nil}}
                       "cid-2" {"u1" {:sse-gen ::sse-reconnected :flow nil}}})
 (reset! !user-chans {"u1" {:chan mid-ch}})
 (with-redefs [send-heartbeat!      (constantly nil)
               start-virtual!       (fn [f] (f))
               start-user-consumer! (spy/spy)
               d*/close-sse!        (spy/spy)
               ;; the snapshot taken before ::sse-reconnected registered
               user-streams         (constantly [["cid-1" ::sse-1]])]
   (enqueue-write! "cid-1" "u1" ::sse-1 (fn [] :fits))
   (enqueue-write! "cid-1" "u1" ::sse-1 (fn [] :overflows))
   (spy/calls d*/close-sse!) := [[::sse-1]])
 @!connections := {"cid-1" {} "cid-2" {"u1" {:sse-gen ::sse-reconnected :flow nil}}}
 (def ^:private after-ch (get-in @!user-chans ["u1" :chan]))
 (some? after-ch) := true
 (identical? mid-ch after-ch) := false
 (reset! !user-chans {})
 (reset! !connections {})

 "a write queued for a stream that has since closed renders nothing; the
  user's other stream still gets its own"
 (def ^:private closed-stream-write (spy/spy))
 (def ^:private live-stream-write (spy/spy))
 (def ^:private shared-ch (chan 10))
 (reset! !connections {"cid-1" {"u1" {:sse-gen ::sse-a :flow nil}}
                       "cid-2" {"u1" {:sse-gen ::sse-b :flow nil}}})
 (reset! !user-chans {"u1" {:chan shared-ch}})
 (with-redefs [send-heartbeat! (constantly nil)]
   (enqueue-write! "cid-1" "u1" ::sse-a closed-stream-write)
   (enqueue-write! "cid-2" "u1" ::sse-b live-stream-write)
   ;; ::sse-a closes (its on-close); the user keeps ::sse-b, so the queue stays
   (unregister-connection! :comp "cid-1" ::sse-a {:user/id "u1"})
   ((poll! shared-ch))
   ((poll! shared-ch)))
 (spy/not-called? closed-stream-write) := true
 (spy/called-once? live-stream-write) := true
 (reset! !user-chans {})
 (reset! !connections {}))
