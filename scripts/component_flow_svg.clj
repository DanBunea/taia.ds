;; Generates the component-flow animations (SMIL SVGs) in docs/img/:
;;
;;   component-flow.svg          a click on the counter, through the flow and back
;;   repl-event-flow.svg         a REPL send-event! into a connected component's flow
;;   connected-invoke-flow.svg   a connected component whose INIT enters a state
;;                               with an :invoke: a spinner first, the :src in
;;                               the invoke proc, the landed state down the stream
;;
;;   bb scripts/component_flow_svg.clj      ; then `bb component-flow-gif` renders the GIFs
;;
;; All are drawn after the whiteboard sketch: on the left what talks to the
;; flow (the browser; the REPL), on the right the flow — in-chan → :controller
;; → :view → out-chan, and the :invoke proc beside the controller — with the
;; example's code inside the procs. A message travels the wires step by step
;; (each scene's steps): it moves, the box it reaches glows, the caption under
;; the picture explains, next step. Colours are ramon.css (tbc.polylith); the
;; look follows multi-agent's architecture video. Keep the code shown in sync
;; with basics/counter*.clj and live/live_counter*.clj; the counters have no
;; :invoke, so there the invoke proc is drawn idle. The third scene's weather
;; card is a simplified example 8 (live.live-weather).

(require '[clojure.string :as str])

;;; Palette (ramon.css) and fonts

(def PINK "#e92063")
(def BODY-BG "#f8f6f6")
(def CHROME "#0d1a15")
(def TEXT "#111827")
(def MUTED "#707683")
(def ACCENT-TEXT "#8a4a56")
(def ACCENT-BG "#fdeef0")
(def ACCENT-BORDER "#e8b4bc")
(def SESSION-BG "#fdf2f6")
(def SESSION-DIVIDER "#f3dfe3")
(def BOX-BORDER "#d9d2d5")
(def WIRE "#cfc6c9")
(def SUCCESS "#16a34a")
(def EVENT-C PINK)        ; a browser event
(def CTX-C "#7c3aed")     ; the new ctx, controller → view
(def HTML-C "#059669")    ; the render, view → browser
(def SERVER-C "#f59e0b")  ; a server event (send-event!)
(def INVOKE-C "#0284c7")  ; an :invoke, and the event it raises
(def SANS "Poppins, system-ui, -apple-system, 'Segoe UI', sans-serif")
(def MONO "ui-monospace, SFMono-Regular, Menlo, Consolas, monospace")

(def W 1280)
(def H 720)

;;; Shared geometry: the flow on the right, the left column, the caption strip

(def left-col {:x 32 :y 96 :w 300 :h 494})
(def flow-box {:x 420 :y 96 :w 828 :h 494})
(def controller {:x 540 :y 116 :w 680 :h 190})
(def view {:x 540 :y 420 :w 680 :h 156})
(def invoke-idle {:x 900 :y 346 :w 320 :h 52})
(def pill {:w 112 :h 40})
(def in-chan [420 230])
(def out-chan [420 520])

;;; The scene being drawn: its length and its steps (bound per scene)

(def ^:dynamic *T* 27.0)
(def ^:dynamic *steps* [])

;;; SVG helpers

(defn esc [s] (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")))
(defn fx [n] (format "%.4f" (double n)))
(defn kt [t] (fx (/ (max 0.0 (min *T* t)) *T*)))
(defn dur [] (str "dur=\"" *T* "s\" repeatCount=\"indefinite\""))

(defn anim-opacity
  "Opacity keyframes: `pts` is [[t v] …] (seconds, value), held flat before
   the first and after the last."
  [pts]
  (let [pts (concat [[0 (second (first pts))]] pts [[*T* (second (last pts))]])]
    (str "<animate attributeName=\"opacity\" values=\"" (str/join ";" (map (comp fx second) pts))
         "\" keyTimes=\"" (str/join ";" (map (comp kt first) pts)) "\" " (dur) "/>")))

(defn window
  "Visible (at `peak`) from t0 to t1, with short fades."
  ([t0 t1] (window t0 t1 1))
  ([t0 t1 peak]
   (let [f 0.25]
     (anim-opacity [[t0 0] [(+ t0 f) peak] [(- t1 f) peak] [t1 0]]))))

(defn motion
  "Moves the element along `path` between t0 and t1, at constant speed."
  [path t0 t1]
  (str "<animateMotion path=\"M " (str/join " L " (map #(str/join " " %) path))
       "\" keyPoints=\"0;0;1;1\" keyTimes=\"0;" (kt t0) ";" (kt t1) ";1\" calcMode=\"linear\" " (dur) "/>"))

(defn attrs [m] (str/join " " (for [[k v] m] (str (name k) "=\"" v "\""))))

(defn rect [{:keys [x y w h]} & {:as as}]
  (str "<rect x=\"" x "\" y=\"" y "\" width=\"" w "\" height=\"" h "\" " (attrs as) "/>"))

(defn text [x y s & {:as as}]
  (str "<text x=\"" x "\" y=\"" y "\" " (attrs as) ">" s "</text>"))

(defn grow [{:keys [x y w h]} d] {:x (- x d) :y (- y d) :w (+ w (* 2 d)) :h (+ h (* 2 d))})

(defn pill-box [[cx cy]] {:x (- cx (/ (:w pill) 2)) :y (- cy (/ (:h pill) 2)) :w (:w pill) :h (:h pill)})

(defn flip
  "Two values in the same place: `before` until t, `after` from t."
  [t before after]
  (str "<g>" (anim-opacity [[t 1] [(+ t 0.01) 0]]) before "</g>"
       "<g opacity=\"0\">" (anim-opacity [[t 0] [(+ t 0.01) 1]]) after "</g>"))

(defn appear
  "`content`, hidden until t."
  [t content]
  (str "<g opacity=\"0\">" (anim-opacity [[t 0] [(+ t 0.15) 1]]) content "</g>"))

;;; Code, as coloured spans

(def kw-c ACCENT-TEXT)
(def str-c "#16a34a")
(def num-c "#b45309")

(defn code-line
  "A mono line from [[text colour] …] segments (a bare string is plain text)."
  ([x y segs] (code-line x y segs {}))
  ([x y segs {:keys [size fill] :or {size 14 fill TEXT}}]
   (str "<text x=\"" x "\" y=\"" y "\" font-family=\"" MONO "\" font-size=\"" size "\" fill=\"" fill "\" xml:space=\"preserve\">"
        (str/join (for [s segs]
                    (if (string? s)
                      (esc s)
                      (str "<tspan fill=\"" (second s) "\">" (esc (first s)) "</tspan>"))))
        "</text>")))

;;; Drawing

(defn proc-box [{:keys [x y w] :as b} title subtitle]
  (str (rect b :rx 14 :fill "#ffffff" :stroke BOX-BORDER :stroke-width 1.5)
       (text (+ x 24) (+ y 36) (esc title) :font-size 22 :font-weight 600 :fill TEXT)
       (text (+ x w -24) (+ y 36) (esc subtitle) :font-size 13 :font-family MONO :fill MUTED :text-anchor "end")
       "<line x1=\"" (+ x 18) "\" y1=\"" (+ y 50) "\" x2=\"" (+ x w -18) "\" y2=\"" (+ y 50) "\" stroke=\"#eee8ea\" stroke-width=\"1.5\"/>"))

(defn chan-pill [at label & [dashed?]]
  (let [b (pill-box at)]
    (str (rect b :rx (/ (:h pill) 2) :fill ACCENT-BG :stroke ACCENT-BORDER :stroke-width 1.5
               :stroke-dasharray (if dashed? "6 5" "none"))
         (text (first at) (+ (second at) 6) (esc label) :text-anchor "middle" :font-size 15 :font-weight 500 :fill ACCENT-TEXT))))

(defn invoke-box
  "The :invoke proc, idle: dashed and greyed, `note` on its right."
  [{:keys [x y w h] :as b} note]
  (str (rect b :rx 12 :fill "#ffffff" :stroke BOX-BORDER :stroke-width 1.5 :stroke-dasharray "6 5")
       (text (+ x 18) (+ y (/ h 2) 6) "invoke" :font-size 18 :font-weight 600 :fill MUTED)
       (text (+ x w -16) (+ y (/ h 2) 5) (esc note) :font-size 12 :fill MUTED :text-anchor "end")))

(defn wire [pts & [dashed?]]
  (str "<polyline points=\"" (str/join " " (map #(str/join "," %) pts)) "\" fill=\"none\" stroke=\"" WIRE
       "\" stroke-width=\"2.5\" marker-end=\"url(#arrow)\"" (when dashed? " stroke-dasharray=\"8 6\"") "/>"))

(defn glows
  "One pink outline per target ({key [box rx]}); it pulses during every step
   whose :glow names it."
  [targets]
  (str/join
   (for [[k [b rx]] targets
         :let [ws (for [{[t0 t1] :t g :glow} *steps* :when (some #{k} g)] [t0 t1])]
         :when (seq ws)]
     (str "<rect " (attrs (let [{:keys [x y w h]} (grow b 8)] {:x x :y y :width w :height h}))
          " rx=\"" (+ rx 6) "\" fill=\"none\" stroke=\"" PINK "\" stroke-width=\"4\" opacity=\"0\">"
          (anim-opacity
           (concat [[0 0]]
                   (mapcat (fn [[t0 t1]]
                             (concat [[t0 0]]
                                     (for [t (range (+ t0 0.2) (- t1 0.2) 0.25)]
                                       [t (+ 0.3 (* 0.4 (Math/pow (Math/sin (* 2.2 (- t t0))) 2)))])
                                     [[(- t1 0.01) 0]]))
                           ws)))
          "</rect>"))))

(defn code-block
  "Code lines [[y group segs] …] at x, each group lit (a soft band of width
   `w`) during the steps whose :code names it."
  ([code x] (code-block code x 632 14))
  ([code x w size]
   (str
    (str/join
     (for [[y group _] code
           :when group
           :let [ws (for [{[t0 t1] :t c :code} *steps* :when (some #{group} c)] [t0 t1])]
           :when (seq ws)]
       (str "<rect x=\"" (- x 8) "\" y=\"" (- y (+ size 2)) "\" width=\"" w "\" height=\"" (+ size 8) "\" rx=\"5\" fill=\"" ACCENT-BG
            "\" stroke=\"" ACCENT-BORDER "\" opacity=\"0\">"
            (anim-opacity (concat [[0 0]] (mapcat (fn [[t0 t1]] [[t0 0] [(+ t0 0.3) 1] [(- t1 0.3) 1] [t1 0]]) ws)))
            "</rect>")))
    (str/join (for [[y _ segs] code] (code-line x y segs {:size size}))))))

(defn packet [{:keys [path move label color]}]
  (let [[t0 t1] move
        w (+ 28 (* 8.1 (count label)))]
    (str "<g opacity=\"0\">"
         (anim-opacity [[(- t0 0.2) 0] [t0 1] [(+ t1 0.25) 1] [(+ t1 0.5) 0]])
         (motion path t0 t1)
         "<rect x=\"" (- (/ w 2)) "\" y=\"-16\" width=\"" w "\" height=\"32\" rx=\"16\" fill=\"" color "\"/>"
         (text 0 5 (esc label) :text-anchor "middle" :font-size 13 :font-weight 600 :font-family MONO :fill "#ffffff")
         "</g>")))

(defn caption [i {[t0 t1] :t :keys [title] lines :text}]
  (str "<g opacity=\"0\">" (window t0 t1)
       "<circle cx=\"66\" cy=\"636\" r=\"15\" fill=\"" PINK "\"/>"
       (text 66 641 (inc i) :text-anchor "middle" :font-size 14 :font-weight 700 :fill "#ffffff")
       (text 94 642 (esc title) :font-size 20 :font-weight 600 :fill TEXT)
       (str/join (map-indexed (fn [j l] (text 94 (+ 668 (* 21 j)) (esc l) :font-size 15 :fill MUTED)) lines))
       "</g>"))

(defn yours-overlay
  "The opening frame: during the steps marked :yours, everything but the
   developer's two boxes (`boxes`: the controller and the view), the title
   and the caption strip fades back, and each of the two gets a tag."
  [boxes]
  (let [ws (for [{[t0 t1] :t y :yours} *steps* :when y] [t0 t1])]
    (when (seq ws)
      (let [at  (fn [peak] (anim-opacity (concat [[0 0]] (mapcat (fn [[t0 t1]] [[t0 0] [(+ t0 0.3) peak] [(- t1 0.4) peak] [t1 0]]) ws))))
            vis (at 1)]
        (str
         "<mask id=\"yours\">" (rect {:x 0 :y 0 :w W :h H} :fill "#ffffff")
         (rect {:x 0 :y 0 :w W :h 84} :fill "#000000")
         (rect {:x 0 :y 600 :w W :h 120} :fill "#000000")
         (str/join (for [b boxes] (rect (grow b 6) :rx 18 :fill "#000000")))
         "</mask>"
         "<rect x=\"0\" y=\"0\" width=\"" W "\" height=\"" H "\" fill=\"" BODY-BG "\" mask=\"url(#yours)\" opacity=\"0\">"
         (at 0.82) "</rect>"
         ;; the tags
         (str "<g opacity=\"0\">" vis
              (str/join
               (for [{:keys [x y w]} boxes]
                 (str (rect {:x (+ x w -156) :y (- y 14) :w 140 :h 28} :rx 14 :fill PINK)
                      (text (+ x w -86) (+ y 5) "you write this" :text-anchor "middle" :font-size 14 :font-weight 600 :fill "#ffffff"))))
              "</g>"))))))

(defn- shift-time
  "`v` moved `d` seconds later: a time, or a [t0 t1] window; anything else as it is."
  [d v]
  (let [later #(if (number? %) (+ % d) %)]
    (cond (number? v)                          (+ v d)
          (and (vector? v) (number? (first v))) (-> v (update 0 later) (update 1 later))
          :else                                v)))

(def ^:private untimed-keys #{:title :text :glow :code})

(defn- shift-step
  "One step moved `d` seconds later, its packets' moves included."
  [d step]
  (let [shift-packet #(update % :move (partial shift-time d))]
    (cond-> (reduce-kv (fn [m k v] (assoc m k (if (untimed-keys k) v (shift-time d v)))) {} step)
      (:packet step)  (update :packet shift-packet)
      (:packets step) (update :packets (partial mapv shift-packet)))))

(defn shift-steps
  "Every time in `steps` moved `d` seconds later."
  [d steps]
  (map (partial shift-step d) steps))

(defn page
  "The shared chrome around a scene's `body`: background, title, the glows
   (`glow-targets` {key [box rx]}), the moving packets (a step's :packet or
   :packets), the caption strip."
  [{:keys [title subtitle generated yours]} body glow-targets]
  (str
   "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " W " " H "\" width=\"" W "\" height=\"" H "\" font-family=\"" SANS "\">\n"
   "<!-- GENERATED by scripts/component_flow_svg.clj — edit that, not this file. " generated
   ", " *T* " s loop. `bb component-flow-gif` renders the GIF. -->\n"
   "<defs><marker id=\"arrow\" viewBox=\"0 0 10 10\" refX=\"9\" refY=\"5\" markerWidth=\"7\" markerHeight=\"7\" orient=\"auto-start-reverse\">"
   "<path d=\"M 0 0 L 10 5 L 0 10 z\" fill=\"" WIRE "\"/></marker></defs>\n"
   (rect {:x 0 :y 0 :w W :h H} :fill BODY-BG)
   (text 32 46 (esc title) :font-size 24 :font-weight 600 :fill TEXT)
   (text 32 72 (esc subtitle) :font-size 14 :fill MUTED)
   body
   (glows glow-targets)
   (str/join (map packet (mapcat #(cond-> (vec (:packets %)) (:packet %) (conj (:packet %))) *steps*)))
   (yours-overlay yours)
   ;; caption strip
   (rect {:x 32 :y 606 :w 1216 :h 98} :rx 16 :fill "#ffffff" :stroke ACCENT-BORDER :stroke-width 1.5)
   (str/join (map-indexed caption *steps*))
   "\n</svg>\n"))

(defn frame
  "Scene 1's picture: the left column, then the flow on the right with the
   chans on its left edge."
  [{:keys [left controller-sub controller-code view-sub view-code extras glow-targets] :as scene}]
  (page scene
        (str
         left
         (rect flow-box :rx 16 :fill "#ffffff" :fill-opacity "0.55" :stroke BOX-BORDER :stroke-width 1.5)
         (text 444 136 "flow" :font-size 26 :font-weight 600 :fill TEXT)
         (proc-box controller "controller" controller-sub)
         (code-block controller-code (+ (:x controller) 24))
         (proc-box view "view" view-sub)
         (code-block view-code (+ (:x view) 24))
         (wire [[478 230] [536 230]])
         (wire [[660 308] [660 416]])
         (text 674 368 ":to-view → :from-controller" :font-size 13 :font-family MONO :fill MUTED)
         (invoke-box invoke-idle "idle · the counter has no :invoke")
         (wire [[1010 308] [1010 344]] true)
         (wire [[1110 346] [1110 310]] true)
         (text 1002 332 ":to-invoke" :font-size 12 :font-family MONO :fill MUTED :text-anchor "end")
         (text 1118 332 ":from-invoke" :font-size 12 :font-family MONO :fill MUTED)
         (wire [[538 520] [480 520]])
         (chan-pill in-chan "in-chan")
         (chan-pill out-chan "out-chan")
         extras)
        (merge {:flow       [flow-box 16]
                :controller [controller 14]
                :view       [view 14]
                :invoke     [invoke-idle 12]
                :in-chan    [(pill-box in-chan) 20]
                :out-chan   [(pill-box out-chan) 20]}
               glow-targets)))

(defn cursor-click
  "A pointer that moves onto (x, y) and clicks at t."
  [t [x y]]
  (str "<g opacity=\"0\">" (anim-opacity [[(- t 0.8) 0] [(- t 0.6) 1] [(+ t 0.6) 1] [(+ t 0.9) 0]])
       "<animateTransform attributeName=\"transform\" type=\"translate\" values=\""
       (+ x 74) " " (+ y 46) ";" (+ x 74) " " (+ y 46) ";" x " " y ";" x " " y "\" keyTimes=\"0;"
       (kt (- t 0.6)) ";" (kt (- t 0.05)) ";1\" " (dur) "/>"
       "<path d=\"M0 0 L0 18 L5 14 L9 22 L12.5 20.5 L8.5 12.5 L14.5 12.5 Z\" fill=\"" TEXT "\" stroke=\"#ffffff\" stroke-width=\"1.4\"/></g>"))

;;; ---------------------------------------------------------------------------
;;; Scene 1 — a click on the counter (one-shot), then the idea of send-event!
;;; ---------------------------------------------------------------------------

(def counter-steps
  [{:t [0.0 3.8]
    :glow [:flow]
    :title "A component is a flow"
    :text ["Three procs between an in-chan and an out-chan: the controller runs the state machine, invoke runs a state's"
           ":src, the view renders. The counter has no :invoke, so that proc stays idle; every event travels the same wires."]}
   {:t [3.8 7.8]
    :click 4.0
    :packet {:path [[334 230] [420 230] [538 230]] :move [4.3 5.3] :label "[:INCREMENT {}] + {:count 1}" :color EVENT-C}
    :glow [:in-chan]
    :title "A click puts an event on the in-chan"
    :text ["The POST carries the event and the component's signals: [:INCREMENT {}] with {\"counter1\": {\"count\": 1, \"state\": \"displayed\"}}."]}
   {:t [7.8 11.6]
    :glow [:controller]
    :code [:inc :machine]
    :title "The controller runs the state machine"
    :text [":INCREMENT → (increment ctx {}) → :memory {:count 2}."
           "Nothing is kept: the next event starts again from what the page sends."]}
   {:t [11.6 15.0]
    :packet {:path [[660 308] [660 418]] :move [11.8 12.6] :label "ctx {:memory {:count 2}}" :color CTX-C}
    :glow [:view]
    :title "The new ctx goes to the view"
    :text ["One connection inside the flow: the controller's :to-view feeds the view's :from-controller."]}
   {:t [15.0 18.4]
    :glow [:view]
    :code [:render]
    :title "The view renders"
    :text ["(counter ctx) → hiccup: the new count, and the signals the page will send back next time."]}
   {:t [18.4 23.4]
    :packet {:path [[538 520] [420 520] [334 520]] :move [18.6 19.6] :label "<div id=\"counter1\"> … 2 …" :color HTML-C}
    :glow [:out-chan :card :signals]
    :morph 19.6
    :title "Out of the out-chan, into the page"
    :text ["Datastar morphs #counter1 by id, and the signals now hold {\"counter1\": {\"count\": 2, …}}."
           "A one-shot component's flow stops here: every click builds its own."]}])

(def counter-opening
  {:t [0.0 4.6]
   :yours true
   :title "You write two things: a controller and a view"
   :text ["The controller is a state machine of plain functions; the view is a render fn, ctx → hiccup."
          "taia.ds does the rest: the route, finding your two namespaces, the flow and its chans, the signals, the morph."]})

(def card {:x 52 :y 142 :w 260 :h 210})
(def signals {:x 52 :y 404 :w 260 :h 92})

(defn- counter-browser
  "Scene 1's left column: the counter card, clicked at `click-t`, and its
   signals, both changing at `morph-t`."
  [click-t morph-t]
  (str
   (rect left-col :rx 16 :fill "#ffffff" :stroke BOX-BORDER :stroke-width 1.5)
   (text 52 128 "BROWSER" :font-size 13 :font-weight 600 :fill MUTED :letter-spacing "0.08em")
   (rect card :rx 12 :fill "#ffffff" :stroke "#eee8ea" :stroke-width 1.5)
   (text 72 180 "Counter" :font-size 20 :font-weight 600 :fill TEXT)
   (flip morph-t
         (text 72 258 "1" :font-size 60 :font-weight 700 :fill TEXT)
         (text 72 258 "2" :font-size 60 :font-weight 700 :fill TEXT))
   (rect {:x 72 :y 282 :w 48 :h 38} :rx 19 :fill PINK)
   (text 96 307 "−" :text-anchor "middle" :font-size 20 :font-weight 600 :fill "#ffffff")
   (rect {:x 128 :y 282 :w 48 :h 38} :rx 19 :fill PINK)
   "<rect x=\"128\" y=\"282\" width=\"48\" height=\"38\" rx=\"19\" fill=\"" ACCENT-TEXT "\" opacity=\"0\">"
   (anim-opacity [[click-t 0] [(+ click-t 0.05) 1] [(+ click-t 0.35) 1] [(+ click-t 0.5) 0]]) "</rect>"
   (text 152 307 "+" :text-anchor "middle" :font-size 20 :font-weight 600 :fill "#ffffff")
   (rect {:x 184 :y 282 :w 84 :h 38} :rx 19 :fill "#eef1f5")
   (text 226 306 "Reset" :text-anchor "middle" :font-size 15 :fill TEXT)
   (cursor-click click-t [156 304])
   (text 52 392 "SIGNALS · data-signals" :font-size 13 :font-weight 600 :fill MUTED :letter-spacing "0.08em")
   (rect signals :rx 12 :fill SESSION-BG :stroke SESSION-DIVIDER :stroke-width 1.5)
   (code-line 68 432 ["{" ["\"counter1\"" str-c] ":"])
   (flip morph-t
         (code-line 68 454 [" {" ["\"count\"" str-c] ": " ["1" num-c] ","])
         (code-line 68 454 [" {" ["\"count\"" str-c] ": " ["2" num-c] ","]))
   (code-line 68 476 ["  " ["\"state\"" str-c] ": " ["\"displayed\"" str-c] "}}"])
   (text 52 552 "the signals ride every request;" :font-size 13 :fill MUTED)
   (text 52 570 "this component's slice becomes :memory" :font-size 13 :fill MUTED)
   (wire [[334 230] [362 230]])
   (wire [[362 520] [336 520]])))

(defn counter-scene []
  (let [click-t (some :click *steps*)
        morph-t (some :morph *steps*)]
    (frame
     {:title "taia.ds — a component is a flow"
      :subtitle "clojure.core.async.flow · in-chan → controller → view → out-chan"
      :generated "A click on the counter, through the component flow"
      :yours [controller view]
      :controller-sub "basics.counter-controller"
      :controller-code
      [[194 :inc ["(defn " ["increment" kw-c] " [ctx _] (update-in ctx [" [":memory" kw-c] " " [":count" kw-c] "] inc))"]]
       [224 nil ["(def machine"]]
       [244 nil ["  {" [":id" kw-c] " " [":counter" kw-c] " " [":initial" kw-c] " " [":displayed" kw-c]]]
       [264 nil ["   " [":states" kw-c] " {" [":displayed" kw-c] " {" [":on" kw-c] " {" [":INIT" kw-c] "      {" [":actions" kw-c] " seed}"]]
       [284 :machine ["                             " [":INCREMENT" kw-c] " {" [":actions" kw-c] " increment} …}}}})"]]]
      :view-sub "basics.counter"
      :view-code
      [[496 nil ["(defn " ["counter" kw-c] " [{" [":keys" kw-c] " [component-id memory] " [":as" kw-c] " ctx}]"]]
       [516 :render ["  [" [":div.card" kw-c] " {" [":id" kw-c] " component-id " [":data-signals" kw-c] " (ds/ctx->data-signals ctx)}"]]
       [536 :render ["   [" [":p.big" kw-c] " (str (" [":count" kw-c] " memory " ["0" num-c] "))]"]]
       [556 nil ["   [" [":button" kw-c] " {" ["\"data-on:click\"" str-c] " (post component-id " ["\"increment\"" str-c] ")} " ["\"+\"" str-c] "] …])"]]]
      :glow-targets {:card    [card 12]
                     :signals [signals 12]}
      :left         (counter-browser click-t morph-t)
      :extras ""})))

;;; ---------------------------------------------------------------------------
;;; Scene 2 — a connected component (the live counter) with two ways in: a
;;; one-shot click (a flow of its own) on the left, a REPL send-event! through
;;; the connection's flow on the right
;;; ---------------------------------------------------------------------------

(def browser2 {:x 32 :y 140 :w 210 :h 450})
(def card2 {:x 46 :y 186 :w 182 :h 250})
(def repl2 {:x 998 :y 140 :w 250 :h 300})
(def flow2 {:x 310 :y 140 :w 656 :h 450})
(def controller2 {:x 386 :y 166 :w 560 :h 186})
(def view2 {:x 386 :y 434 :w 560 :h 148})
(def invoke2 {:x 760 :y 380 :w 186 :h 44})
(def in-chan2 [640 108])
(def out-chan2 [310 480])
(def stream-badge {:x 50 :y 448 :w 132 :h 22})
(def bus-y 108)
(def browser-x 137)
(def repl-x 1123)

(def live-steps
  [{:t [0.0 4.6]
    :yours true
    :title "You write two things: a controller and a view"
    :text ["The controller is a state machine of plain functions; the view is a render fn, ctx → hiccup."
           "taia.ds does the rest: the routes, the flow and its chans, the SSE stream, send-event!, the morph."]}
   {:t [4.6 8.6]
    :glow [:flow :in-chan :stream]
    :title "A connected component: two ways in"
    :text ["The live counter page opened a connection on the nds-connect path: an SSE stream, and a flow that stays up."
           "A click is a one-shot event in a flow of its own; send-event! goes through the connection's flow."]}
   {:t [8.6 12.8]
    :click 9.0
    :packet {:path [[browser-x 140] [browser-x bus-y] [640 bus-y] [640 168]] :move [9.4 10.8] :label "[:INCREMENT {}] + {:count 1}" :color EVENT-C}
    :glow [:in-chan :browser]
    :code [:inc :machine]
    :title "A click: a one-shot +1"
    :text ["@post('/ds/nds/live.live-counter/live1/increment') carries the tab's signals and runs in a flow of its own,"
           "built from the same controller and view; increment takes the count from the memory: 1 → 2."]}
   {:t [12.8 16.6]
    :packets [{:path [[520 354] [520 432]] :move [13.0 13.6] :label "ctx {:count 2}" :color CTX-C}
              {:path [[384 480] [310 480] [190 480]] :move [14.0 15.0] :label "<div#live1> 2" :color HTML-C}]
    :glow [:view :out-chan :card]
    :code [:render]
    :morph 15.0
    :title "…and the render comes back"
    :text ["The view renders the new ctx, and the POST is answered with it: the tab shows 2, and its signals"
           "now hold {\"live1\": {\"count\": 2, \"state\": \"displayed\"}}. The click's flow stops."]}
   {:t [16.6 21.2]
    :type 16.9
    :packet {:path [[repl-x 140] [repl-x bus-y] [640 bus-y] [640 168]] :move [17.8 19.2] :label "[:INCREMENT {:count 2}]" :color SERVER-C}
    :reply 18.0
    :glow [:repl :in-chan]
    :title "The REPL: the same event, into the connection's flow"
    :text ["(ds/send-event! \"live1\" \"demo-user\" \"increment\" {:count 2}): a server event has no request"
           "and no signals, so the REPL sends the memory as params. It answers true at once."]}
   {:t [21.2 24.8]
    :glow [:controller]
    :code [:inc :machine]
    :title "The same controller code runs"
    :text ["increment takes the count from the params this time: 2 → 3. Nothing is kept on the server."
           "The live counter has no :invoke, so the invoke proc stays idle."]}
   {:t [24.8 29.2]
    :packets [{:path [[520 354] [520 432]] :move [25.0 25.6] :label "ctx {:count 3}" :color CTX-C}
              {:path [[384 480] [310 480] [190 480]] :move [26.0 27.0] :label "<div#live1> 3" :color HTML-C}]
    :glow [:out-chan :card :stream]
    :code [:render]
    :morph 27.0
    :title "Down the open stream, into the page"
    :text ["Nobody asked this time, so the render is pushed down the page's SSE stream. The tab shows 3,"
           "and its signals hold {\"live1\": {\"count\": 3, …}} for the next click."]}
   {:t [29.2 33.4]
    :glow [:browser :repl :in-chan]
    :title "Two ways in, the same code"
    :text ["A click and a send-event! are the same kind of message, handled by the same controller and view:"
           "the click in a flow of its own, send-event! in the connection's. You wrote those two; the rest is taia.ds."]}])

(defn- live-browser
  "Scene 2's browser: the live counter card, clicked at `click-t`, showing
   1, then 2 from `morph1`, then 3 from `morph2`; its signals; the open stream."
  [click-t morph1 morph2]
  (let [big (fn [n] (text 62 292 n :font-size 56 :font-weight 700 :fill TEXT))
        signals-of (fn [n]
                     (str (code-line 58 338 ["{" ["\"live1\"" str-c] ": {" ["\"count\"" str-c] ": " [(str n) num-c] ","] {:size 11})
                          (code-line 58 354 ["  " ["\"state\"" str-c] ": " ["\"displayed\"" str-c] "}}"] {:size 11})))]
    (str
     (rect browser2 :rx 16 :fill "#ffffff" :stroke BOX-BORDER :stroke-width 1.5)
     (text 50 166 "BROWSER" :font-size 13 :font-weight 600 :fill MUTED :letter-spacing "0.08em")
     (rect card2 :rx 12 :fill "#ffffff" :stroke "#eee8ea" :stroke-width 1.5)
     (text 62 220 "Live counter" :font-size 18 :font-weight 600 :fill TEXT)
     (flip morph1 (big "1") (flip morph2 (big "2") (big "3")))
     (text 58 318 "signals (data-signals)" :font-size 12 :fill MUTED)
     (flip morph1 (signals-of 1) (flip morph2 (signals-of 2) (signals-of 3)))
     (rect {:x 62 :y 366 :w 150 :h 36} :rx 18 :fill PINK)
     "<rect x=\"62\" y=\"366\" width=\"150\" height=\"36\" rx=\"18\" fill=\"" ACCENT-TEXT "\" opacity=\"0\">"
     (anim-opacity [[click-t 0] [(+ click-t 0.05) 1] [(+ click-t 0.35) 1] [(+ click-t 0.5) 0]]) "</rect>"
     (text 137 389 "+1" :text-anchor "middle" :font-size 15 :font-weight 600 :fill "#ffffff")
     (cursor-click click-t [150 386])
     (rect stream-badge :rx 11 :fill "#f0fdf4" :stroke "#bbf7d0" :stroke-width 1.2)
     "<circle cx=\"63\" cy=\"459\" r=\"4.5\" fill=\"" SUCCESS "\">"
     (anim-opacity (for [t (range 0 (+ *T* 0.01) 0.5)] [t (if (even? (int (* 2 t))) 1 0.35)])) "</circle>"
     (text 73 464 "SSE stream open" :font-size 12 :fill SUCCESS :font-weight 500)
     (text 50 530 "a click POSTs to /ds/nds:" :font-size 12 :fill MUTED)
     (text 50 546 "a one-shot event, in a" :font-size 12 :fill MUTED)
     (text 50 562 "flow of its own" :font-size 12 :fill MUTED))))

(defn- live-repl
  "Scene 2's REPL: `(ds/connections)`, then a send-event! typed from `type-t`,
   answered at `reply-t`."
  [type-t reply-t]
  (let [repl-line (fn [y segs] (code-line (+ (:x repl2) 18) y segs {:size 13 :fill "#e5e7eb"}))
        c-comment "#7d8b85"
        c-str "#86efac"
        c-out "#f9a8d4"]
    (str
     (rect repl2 :rx 16 :fill CHROME :stroke CHROME :stroke-width 1.5)
     (text 1016 172 "REPL" :font-size 13 :font-weight 600 :fill "#9ca3af" :letter-spacing "0.08em")
     (text 1232 172 "the running app" :font-size 11 :fill c-comment :text-anchor "end")
     (repl-line 204 ["(ds/connections)"])
     (repl-line 222 [[";; => {\"live1\"" c-comment]])
     (repl-line 240 [[";;     [\"demo-user\"]}" c-comment]])
     (appear type-t (repl-line 278 ["(ds/send-event!"]))
     (appear (+ type-t 0.25) (repl-line 296 ["  " ["\"live1\"" c-str] " " ["\"demo-user\"" c-str]]))
     (appear (+ type-t 0.5) (repl-line 314 ["  " ["\"increment\"" c-str] " {" [":count" "#f9a8d4"] " " ["2" num-c] "})"]))
     (appear reply-t (repl-line 340 [[";; => true" c-out]]))
     (repl-line 392 [[";; no signals: the memory" c-comment]])
     (repl-line 410 [[";; goes as params" c-comment]]))))

(defn- live-flow
  "Scene 2's flow: the senders' wires along the top into its in-chan, then the
   controller, the idle invoke and the view."
  []
  (let [cx (+ (:x controller2) 22)
        vx (+ (:x view2) 22)]
    (str
     ;; the senders' wires: one line along the top, into the in-chan
     (wire [[browser-x 140] [browser-x bus-y] [582 bus-y]])
     (wire [[repl-x 140] [repl-x bus-y] [698 bus-y]])
     (text 300 100 "POST /ds/nds (a click)" :font-size 12 :font-family MONO :fill MUTED)
     (text 980 100 "send-event!" :font-size 12 :font-family MONO :fill MUTED :text-anchor "end")
     (rect flow2 :rx 16 :fill "#ffffff" :fill-opacity "0.55" :stroke BOX-BORDER :stroke-width 1.5)
     (text 326 176 "flow" :font-size 22 :font-weight 600 :fill TEXT)
     ;; which flow is drawn: the connection's, except while the click's own
     ;; one-shot flow runs
     (let [label (fn [s] (text 704 158 s :font-size 12 :font-family MONO :fill ACCENT-TEXT))
           [click-t0 click-t1] [(first (:t (nth *steps* 2))) (second (:t (nth *steps* 3)))]]
       (flip click-t0
             (label "the connection's flow")
             (flip click-t1 (label "this click's own flow") (label "the connection's flow"))))
     (proc-box controller2 "controller" "live.live-counter-controller")
     (code-block [[244 :inc ["(defn- " ["increment" kw-c] " [ctx {" [":keys" kw-c] " [count]}]"]]
                  [263 :inc ["  (assoc-in ctx [" [":memory" kw-c] " " [":count" kw-c] "]"]]
                  [282 :inc ["            (inc (or count (get-in ctx [" [":memory" kw-c] " " [":count" kw-c] "]) " ["0" num-c] "))))"]]
                  [310 nil ["(def machine"]]
                  [329 :machine ["  … {" [":INCREMENT" kw-c] " {" [":actions" kw-c] " increment} …})"]]]
                 cx 528 13)
     (proc-box view2 "view" "live.live-counter")
     (code-block [[508 nil ["(defn " ["live-counter" kw-c] " [{" [":keys" kw-c] " [component-id memory] " [":as" kw-c] " ctx}]"]]
                  [526 :render ["  [" [":div.card" kw-c] " {" [":data-signals" kw-c] " (ds/ctx->data-signals ctx) …}"]]
                  [544 :render ["   [" [":p.big" kw-c] " (str (" [":count" kw-c] " memory " ["0" num-c] "))]"]]
                  [562 nil ["   [" [":button" kw-c] " … " ["\"+1\"" str-c] "] …])"]]]
                 vx 528 13)
     (wire [[640 128] [640 164]])
     (wire [[520 354] [520 430]])
     (text 534 398 ":to-view → :from-controller" :font-size 12 :font-family MONO :fill MUTED)
     (invoke-box invoke2 "idle")
     (wire [[800 354] [800 378]] true)
     (wire [[906 380] [906 356]] true)
     (wire [[384 480] [368 480]])
     (wire [[254 480] [244 480]])
     (chan-pill in-chan2 "in-chan")
     (chan-pill out-chan2 "out-chan"))))

(defn live-scene []
  (let [[morph1 morph2] (keep :morph *steps*)]
    (page
     {:title "taia.ds — a connected component: the browser and the REPL"
      :subtitle "a click (a one-shot POST) and a server event (send-event!) run the same controller and view"
      :generated "Two ways in: a one-shot click, and a REPL send-event! through the connected live counter's flow"
      :yours [controller2 view2]}
     (str (live-browser (some :click *steps*) morph1 morph2)
          (live-repl (some :type *steps*) (some :reply *steps*))
          (live-flow))
     {:flow       [flow2 16]
      :controller [controller2 14]
      :view       [view2 14]
      :invoke     [invoke2 12]
      :in-chan    [(pill-box in-chan2) 20]
      :out-chan   [(pill-box out-chan2) 20]
      :browser    [browser2 16]
      :card       [card2 12]
      :repl       [repl2 16]
      :stream     [stream-badge 11]})))

;;; ---------------------------------------------------------------------------
;;; Scene 3 — a connected component whose INIT enters a state with an :invoke:
;;; the INIT is answered with the spinner, the :src runs in the invoke proc,
;;; the state it lands in is pushed down the stream. The weather card is a
;;; simplified example 8 (live.live-weather).
;;; ---------------------------------------------------------------------------

(def browser3 {:x 32 :y 96 :w 210 :h 496})
(def card3 {:x 46 :y 140 :w 182 :h 190})
(def stream-badge3 {:x 50 :y 346 :w 132 :h 22})
(def flow3 {:x 310 :y 96 :w 938 :h 496})
(def controller3 {:x 386 :y 116 :w 548 :h 252})
(def view3 {:x 386 :y 420 :w 548 :h 160})
(def invoke3 {:x 1044 :y 116 :w 186 :h 252})
(def in-chan3 [310 200])
(def out-chan3 [310 500])

(def invoke-steps
  [{:t [0.0 4.4]
    :glow [:flow :invoke]
    :title "A connected component whose INIT invokes"
    :text ["The weather card's INIT takes it to :loading, a state with an :invoke: its :src fetches the forecast."
           "A connected component's flow runs with :async? true: every step comes out of it, not only the last."]}
   {:t [4.4 8.4]
    :connect 4.6
    :packet {:path [[228 200] [310 200] [388 200]] :move [4.8 5.8] :label "[:INIT {}]" :color EVENT-C}
    :glow [:browser :in-chan :stream]
    :title "The page connects, and INIT goes in"
    :text ["The page opens its connection on the nds-connect path: an SSE stream, and the component's flow,"
           "which stays up as long as the stream. The connection's event, INIT, goes in on the in-chan."]}
   {:t [8.4 12.0]
    :glow [:controller]
    :code [:init :invoke]
    :title "INIT → :loading, a state with an :invoke"
    :text ["One step: :idle takes INIT to :loading. The step entered a state with an :invoke, so the controller"
           "sends that :invoke out on :to-invoke, with the ctx; and, with :async? true, the step goes to the view too."]}
   {:t [12.0 15.6]
    :packets [{:path [[600 370] [600 418]] :move [12.2 13.0] :label "ctx {:state :loading}" :color CTX-C}
              {:path [[936 200] [1042 200]] :move [12.2 13.0] :label ":invoke {:src fetch}" :color INVOKE-C}]
    :invoke-run [13.0 22.4 24.0]
    :glow [:view :invoke]
    :code [:spinner]
    :title "Two messages at once"
    :text ["The ctx goes to the view, which renders :loading: a spinner. The :invoke goes to the invoke proc,"
           "which runs (fetch ctx) on its own :io thread: the controller is free for other events meanwhile."]}
   {:t [15.6 19.6]
    :packet {:path [[384 500] [310 500] [200 500]] :move [15.8 16.8] :label "<div#w1> spinner" :color HTML-C}
    :morph 16.8
    :glow [:out-chan :card :stream]
    :title "The INIT's answer: the spinner"
    :text ["The first render answers the INIT, and goes down the stream as it opens: the card shows a spinner"
           "while the forecast is still on its way."]}
   {:t [19.6 23.0]
    :glow [:invoke]
    :code [:fetch]
    :title "The :src runs in invoke"
    :text ["(fetch ctx) asks the forecast service for the memory's :city; only this proc waits for it."
           "It returns \"sunny, 14°C\", and invoke raises the event: [:on-done \"sunny, 14°C\"] (an ex-info thrown: :on-error)."]}
   {:t [23.0 26.8]
    :packet {:path [[1044 300] [938 300]] :move [23.2 24.0] :label "[:on-done …]" :color INVOKE-C}
    :glow [:controller]
    :code [:done :show]
    :title "[:on-done …] goes back to the controller"
    :text ["In on :from-invoke, it is one more event: :loading's :on-done takes it to :shown, and show puts"
           "the forecast in the memory. :shown has no :invoke: that was the last step."]}
   {:t [26.8 31.2]
    :packets [{:path [[600 370] [600 418]] :move [27.0 27.8] :label "ctx {:state :shown}" :color CTX-C}
              {:path [[384 500] [310 500] [200 500]] :move [28.6 29.6] :label "<div#w1> sunny, 14°C" :color HTML-C}]
    :morph 29.6
    :glow [:view :out-chan :card :stream]
    :code [:forecast]
    :title "The landed state, pushed down the stream"
    :text ["Nobody is waiting for this render: it is pushed down the page's open SSE stream,"
           "and the spinner becomes the forecast. No click, no request."]}
   {:t [31.2 35.6]
    :glow [:browser :controller :invoke :view]
    :title "One event, two renders"
    :text ["The INIT was answered at once with the spinner; the :src ran in its own proc, off the controller;"
           "the state it landed in came down the stream. You wrote the machine, its :src and the view."]}])

(defn during
  "`content`, shown from t0 to t1 (no fade)."
  [t0 t1 content]
  (str "<g opacity=\"0\">" (anim-opacity [[t0 0] [(+ t0 0.01) 1] [t1 1] [(+ t1 0.01) 0]]) content "</g>"))

(defn spinner
  "A turning arc at (cx, cy)."
  [cx cy r]
  (str "<circle cx=\"" cx "\" cy=\"" cy "\" r=\"" r "\" fill=\"none\" stroke=\"#eee8ea\" stroke-width=\"4\"/>"
       "<g transform=\"translate(" cx " " cy ")\"><path d=\"M " r " 0 A " r " " r " 0 0 1 0 " r "\" fill=\"none\" stroke=\"" PINK
       "\" stroke-width=\"4\" stroke-linecap=\"round\">"
       "<animateTransform attributeName=\"transform\" type=\"rotate\" from=\"0\" to=\"360\" dur=\"1s\" repeatCount=\"indefinite\"/>"
       "</path></g>"))

(defn- invoke-browser
  "Scene 3's browser: the weather card connecting at `connect-t`, its spinner
   from `morph1`, the forecast from `morph2`; the stream badge."
  [connect-t morph1 morph2]
  (let [note (fn [y s] (text 50 y s :font-size 12 :fill MUTED))]
    (str
     (rect browser3 :rx 16 :fill "#ffffff" :stroke BOX-BORDER :stroke-width 1.5)
     (text 50 122 "BROWSER" :font-size 13 :font-weight 600 :fill MUTED :letter-spacing "0.08em")
     (rect card3 :rx 12 :fill "#ffffff" :stroke "#eee8ea" :stroke-width 1.5)
     (text 62 172 "Weather" :font-size 18 :font-weight 600 :fill TEXT)
     (text 212 172 "#w1" :font-size 11 :font-family MONO :fill MUTED :text-anchor "end")
     (during 0 morph1 (text 62 242 "connecting…" :font-size 14 :fill MUTED))
     (during morph1 morph2 (str (spinner 137 236 18)
                                (text 137 290 "loading…" :font-size 13 :fill MUTED :text-anchor "middle")))
     (during morph2 *T* (str (text 62 222 "Cluj" :font-size 14 :fill MUTED)
                             (text 62 262 "sunny, 14°C" :font-size 22 :font-weight 700 :fill TEXT)))
     (appear connect-t
             (str (rect stream-badge3 :rx 11 :fill "#f0fdf4" :stroke "#bbf7d0" :stroke-width 1.2)
                  "<circle cx=\"63\" cy=\"357\" r=\"4.5\" fill=\"" SUCCESS "\">"
                  (anim-opacity (for [t (range 0 (+ *T* 0.01) 0.5)] [t (if (even? (int (* 2 t))) 1 0.35)])) "</circle>"
                  (text 73 362 "SSE stream open" :font-size 12 :fill SUCCESS :font-weight 500)))
     (note 420 "the page connects on the")
     (note 436 "nds-connect path: an SSE")
     (note 452 "stream, and a flow that")
     (note 468 "stays up with it")
     (note 530 "renders come back down")
     (note 546 "the stream"))))

(defn- invoke-procs
  "Scene 3's flow box, with the controller's machine and the view's render."
  []
  (let [cx (+ (:x controller3) 22)
        vx (+ (:x view3) 22)]
    (str
     (rect flow3 :rx 16 :fill "#ffffff" :fill-opacity "0.55" :stroke BOX-BORDER :stroke-width 1.5)
     (text 326 134 "flow" :font-size 22 :font-weight 600 :fill TEXT)
     (proc-box controller3 "controller" "weather-controller")
     (code-block [[192 :fetch ["(defn- " ["fetch" kw-c] " [ctx] (forecast/today (-> ctx " [":memory" kw-c] " " [":city" kw-c] ")))"]]
                  [210 :show ["(defn- " ["show" kw-c] " [ctx f] (assoc-in ctx [" [":memory" kw-c] " " [":forecast" kw-c] "] f))"]]
                  [236 nil ["(def machine"]]
                  [254 nil ["  {" [":initial" kw-c] " " [":idle" kw-c]]]
                  [272 nil ["   " [":states" kw-c]]]
                  [290 :init ["   {" [":idle" kw-c] "    {" [":on" kw-c] " {" [":INIT" kw-c] " {" [":target" kw-c] " " [":loading" kw-c] "}}}"]]
                  [308 :invoke ["    " [":loading" kw-c] " {" [":invoke" kw-c] " {" [":src" kw-c] "     fetch"]]
                  [326 :done ["                       " [":on-done" kw-c] " {" [":target" kw-c] " " [":shown" kw-c] " " [":actions" kw-c] " show}}}"]]
                  [344 nil ["    " [":shown" kw-c] "   {}}})"]]]
                 cx 520 13)
     (proc-box view3 "view" "weather")
     (code-block [[494 nil ["(defn " ["weather" kw-c] " [{" [":keys" kw-c] " [state memory] " [":as" kw-c] " ctx}]"]]
                  [512 nil ["  [" [":div.card" kw-c] " {" [":data-signals" kw-c] " (ds/ctx->data-signals ctx)}"]]
                  [530 :spinner ["   (if (= state " [":loading" kw-c] ") [" [":p.spinner" kw-c] "]"]]
                  [548 :forecast ["       [" [":p" kw-c] " (" [":city" kw-c] " memory) " ["\" \"" str-c] " (" [":forecast" kw-c] " memory)])])"]]]
                 vx 520 13))))

(defn- invoke-proc
  "Scene 3's invoke proc: idle, then `(fetch ctx)` from `arrive`, running
   until `done`, its [:on-done …] until `gone`, idle again."
  [arrive done gone]
  (let [ix (+ (:x invoke3) 18)
        icx (+ (:x invoke3) (/ (:w invoke3) 2))]
    (str
     (proc-box invoke3 "invoke" "")
     (during 0 arrive (text icx 250 "idle" :font-size 14 :fill MUTED :text-anchor "middle"))
     (during gone *T* (text icx 250 "idle" :font-size 14 :fill MUTED :text-anchor "middle"))
     (during arrive gone (code-line ix 200 ["(" ["fetch" kw-c] " ctx)"]))
     (during arrive done (str (spinner icx 250 20)
                              (text icx 300 "on an :io thread" :font-size 12 :fill MUTED :text-anchor "middle")))
     (during done gone (str (code-line ix 250 ["[" [":on-done" kw-c]] {:size 13})
                            (code-line ix 270 [" " ["\"sunny, 14°C\"" str-c] "]"] {:size 13})))
     ;; the connection's flow, noted under invoke
     (text 1050 432 "the connection's flow:" :font-size 12 :font-family MONO :fill ACCENT-TEXT)
     (text 1050 454 "started when the page" :font-size 12 :fill MUTED)
     (text 1050 470 "connected, :async? true;" :font-size 12 :fill MUTED)
     (text 1050 486 "every step comes out" :font-size 12 :fill MUTED))))

(defn- invoke-wires
  "Scene 3's wires and chans."
  []
  (str
   (wire [[242 200] [252 200]])
   (wire [[366 200] [384 200]])
   (wire [[600 370] [600 416]])
   (text 614 398 ":to-view → :from-controller" :font-size 12 :font-family MONO :fill MUTED)
   (wire [[936 200] [1040 200]])
   (text 989 190 ":to-invoke" :font-size 11 :font-family MONO :fill MUTED :text-anchor "middle")
   (wire [[1044 300] [938 300]])
   (text 989 320 ":from-invoke" :font-size 11 :font-family MONO :fill MUTED :text-anchor "middle")
   (wire [[384 500] [368 500]])
   (wire [[254 500] [244 500]])
   (chan-pill in-chan3 "in-chan")
   (chan-pill out-chan3 "out-chan")))

(defn invoke-scene []
  (let [[morph1 morph2] (keep :morph *steps*)]
    (page
     {:title "taia.ds — a connected component whose INIT invokes"
      :subtitle "the INIT is answered with the spinner; the :src runs in the invoke proc; the state it lands in comes down the stream"
      :generated "A connected component's INIT entering a state with an :invoke"}
     (str (invoke-browser (some :connect *steps*) morph1 morph2)
          (invoke-procs)
          (apply invoke-proc (some :invoke-run *steps*))
          (invoke-wires))
     {:flow       [flow3 16]
      :controller [controller3 14]
      :view       [view3 14]
      :invoke     [invoke3 14]
      :in-chan    [(pill-box in-chan3) 20]
      :out-chan   [(pill-box out-chan3) 20]
      :browser    [browser3 16]
      :card       [card3 12]
      :stream     [stream-badge3 11]})))

;;; Write all three

(defn write! [file T steps scene]
  (binding [*T* T *steps* steps]
    (spit file (scene)))
  (println "wrote" file))

(write! "docs/img/component-flow.svg" 28.6 (vec (cons counter-opening (shift-steps 4.6 counter-steps))) counter-scene)
(write! "docs/img/repl-event-flow.svg" 33.8 live-steps live-scene)
(write! "docs/img/connected-invoke-flow.svg" 35.6 invoke-steps invoke-scene)
