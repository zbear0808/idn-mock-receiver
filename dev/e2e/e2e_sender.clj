(ns e2e-sender
  "laser-show's half of the stage breakdown (run.sh stages): the app in test
   mode, streaming the default show's first cue to the mock's units, with
   wrappers that stamp each tick and each send. Needs laser-show's classpath."
  (:require [laser-show.app :as app]
            [laser-show.backend.output-runtime :as output-runtime]
            [laser-show.backend.streaming-engine :as se]
            [laser-show.events.core :as events]
            [laser-show.idn.hello :as hello]
            [laser-show.idn.stream :as stream]
            [laser-show.services.show-clock :as show-clock]
            [laser-show.state.core :as state])
  (:import [java.util.concurrent ConcurrentLinkedQueue]))

(def ticks (ConcurrentLinkedQueue.))
(def sends (ConcurrentLinkedQueue.))
(def ^ThreadLocal syscall (ThreadLocal.))

(defn wrap! []
  ;; tick start (state read) -> snapshot published
  (alter-var-root #'show-clock/tick!
                  (fn [f] (fn [now-ns wall-ms]
                            (let [snap (f now-ns wall-ms)]
                              (.add ticks (long-array [(:tick snap) now-ns (:at-ns snap)]))
                              snap))))
  (alter-var-root #'hello/send-packet-to
                  (fn [f] (fn [socket packet address port]
                            (.set syscall (System/nanoTime))
                            (f socket packet address port))))
  ;; frame picked up by the engine -> encoded -> handed to the socket
  (alter-var-root #'se/send-frame!
                  (fn [f] (fn [engine frame session owner source ctx]
                            (let [t0 (System/nanoTime)
                                  r (f engine frame session owner source ctx)
                                  t1 (System/nanoTime)]
                              (.add sends (long-array [(:target-port session) @(:sequence-counter session)
                                                       (or (:tick ctx) -1) (:rendered-at-ns ctx) t0
                                                       (.get syscall) t1 (count frame)]))
                              r)))))

(defn projector [i]
  {:name (str "P" i) :host "127.0.0.1" :port (+ 7300 i) :service-id 0 :enabled? true
   :zone-groups [] :exclude-from-all? false :tags #{}
   :scan-rate stream/DEFAULT_SCAN_RATE
   :output-config {:color-bit-depth 8 :xy-bit-depth 16}})

(defn dump [^String path rows]
  (with-open [w (java.io.PrintWriter. path)]
    (doseq [^longs r rows] (.println w (apply str (interpose "," (seq r)))))))

(defn -main [n secs out]
  (let [n (parse-long n)]
    (wrap!)
    (app/start-test!)
    (events/write-state! assoc :projectors
                         (into {} (for [i (range n)] [(keyword (str "p" i)) (projector i)])))
    (events/dispatch! {:event/type :grid/trigger-cell :col 0 :row 0})
    (show-clock/start!)
    (events/dispatch! {:event/type :idn/start-multi-streaming})
    (Thread/sleep (* 1000 (parse-long secs)))
    (println "status" (pr-str (get-in (state/get-raw-state) output-runtime/status-path)))
    (println "playback" (pr-str (:playback (state/get-raw-state))))
    (dump (str out "-ticks.csv") ticks)
    (dump (str out "-sends.csv") sends)
    (println "SENDER-DONE" (count ticks) (count sends))
    (flush)
    (.halt (Runtime/getRuntime) 0)))
