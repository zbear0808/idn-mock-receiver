(ns idn-mock.buffer
  "A channel's buffer, as a DAC with one would have it: how much time is in
   it, when each frame plays, and how often it runs dry. Pure bookkeeping on
   arrival times, no thread or timer: whoever draws takes the latest frame
   that is due (shown; idn-mock.sim.live gives the 3D view's their times).

   Its size is a time, not a number of frames: what it is for, a late frame,
   is late by a time, whatever the frame rate, and the size is the delay it
   adds. The first frame waits for size ms, then the frames play one after
   another, so each may come up to size ms late. When what has arrived is
   over and no frame has come, it has run dry: a DAC repeats the last frame
   (Stream §3.3), here until the next has waited size ms again. Frames that
   come early may fill it to twice its size, or a frame over it if that is
   more; past that one is dropped, as an overrun (Stream §3.3) is.

   A frame plays for the stream's usual time between frames, from its
   timestamps, or its duration when that is longer. The duration alone won't
   do: it is how long the frame takes to draw, and a sender whose frames draw
   faster than they come means them to be repeated, which is no underrun.
   A single long gap doesn't change the usual time, since that is what the
   buffer is there for; several in a row are a new frame rate. Frames sent
   close together to catch up after one count with it, or they would make the
   usual time too short, and drain the buffer with no frame late.")

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:const max-ms
  "The largest buffer: Hello §7.2's link timeout, past which a silent
   sender is gone anyway."
  1000)

(def ^:private ^:const smoothing 32)
(def ^:private ^:const new-rate-after 8)

;; Times in ns. mode: 0 empty (no frame yet, or stopped), 1 has frames, 2 dry
(defrecord Buffer [^long size ^long mode
                   ^long end     ; when all that has arrived is over
                   ^long resume  ; after running dry, when it plays again
                   ^long spare   ; what was left when the last frame came
                   ^long period ^long intervals ^long gaps ; the usual interval, how many it's from, long ones in a row
                   ^long owed    ; the last long interval's time over the usual, until frames catch up
                   ^long last-ts ^long last-ns
                   ^long dry-count ^long dropped ^long dry-ns ^long active-ns
                   ^long play-at]) ; when the last frame plays, -1 when it was dropped

(defn valid-ms? [n]
  (and (int? n) (<= 0 (long n)) (<= (long n) (long max-ms))))

(defn buffer
  "An empty buffer of ms milliseconds."
  [ms]
  (Buffer. (* 1000000 (long ms)) 0 0 0 0 0 0 0 0 -1 -1 0 0 0 0 -1))

(defn size-ms ^long [^Buffer b] (quot (.-size b) 1000000))

(defn advance
  "b at time now (ns): whether it has run dry since, and for how long."
  ^Buffer [^Buffer b now]
  (let [now (long now)
        mode (.-mode b)
        end (.-end b)
        from (if (neg? (.-last-ns b)) now (.-last-ns b))
        ;; One frame alone has no usual time to be late by
        runs-dry? (and (= 1 mode) (pos? (.-intervals b)) (< end now))
        dry-from (if (or runs-dry? (= 2 mode)) (max end from) now)
        refilling (max 0 (- (min now (.-resume b)) from))]
    (Buffer. (.-size b) (if runs-dry? 2 mode) end (.-resume b) (.-spare b)
             (.-period b) (.-intervals b) (.-gaps b) (.-owed b) (.-last-ts b) now
             (if runs-dry? (inc (.-dry-count b)) (.-dry-count b)) (.-dropped b)
             (+ (.-dry-ns b) refilling (- now dry-from))
             (+ (.-active-ns b) (- now from)) (.-play-at b))))

(defn- interval
  "Time since the frame before, ns: by the timestamps (µs, wrapping at 32
   bits) when they went forward, else by arrival. 0 for a first frame."
  ^long [^Buffer b ^long now ^long ts]
  (if (neg? (.-last-ns b))
    0
    (let [d (if (or (neg? ts) (neg? (.-last-ts b))) 0 (bit-and (- ts (.-last-ts b)) 0xFFFFFFFF))]
      (if (and (pos? d) (< d 0x80000000))
        (* 1000 d)
        (- now (.-last-ns b))))))

(defn frame
  "b after a frame arrived at now (ns), with its timestamp and duration
   (µs, either may be nil)."
  ^Buffer [^Buffer b now timestamp duration-us]
  (let [now (long now)
        ts (if timestamp (long timestamp) -1)
        draw-ns (if duration-us (* 1000 (long duration-us)) 0)
        d (interval b now ts)
        n (.-intervals b)
        old (.-period b)
        gap? (and (pos? n) (> d (* 2 old)))
        gaps (if gap? (inc (.-gaps b)) 0)
        restart? (or (zero? n) (>= gaps (long new-rate-after)))
        short? (and (pos? n) (< (* 2 d) old))
        caught-up (if short? (min (.-owed b) (- old d)) 0)
        owed (cond restart? 0 gap? (- d old) short? (- (.-owed b) caught-up) :else 0)
        intervals (long (cond (not (pos? d)) n
                              restart? 1
                              gap? n
                              :else (min (long smoothing) (inc n))))
        period (long (cond (not (pos? d)) old
                           restart? d
                           gap? old
                           :else (+ old (quot (- (+ d caught-up) old) intervals))))
        play (max period draw-ns)
        size (.-size b)
        ^Buffer a (advance b now)
        mode (.-mode a)
        ;; The second frame tells how long the first one plays
        end (if (and (= 1 mode) (zero? n)) (+ (.-last-ns b) size play) (.-end a))
        fresh? (or (not= 1 mode) (< end now))
        spare (if fresh? 0 (- end now))
        ;; A frame over, at least: after a late one the next is early by as
        ;; much, and dropping it would only run the buffer dry
        full? (> spare (+ size (max size play)))]
    (Buffer. size 1
             (cond fresh? (+ now size play) full? end :else (+ end play))
             (cond (= 2 mode) (+ now size) fresh? 0 :else (.-resume a))
             spare period intervals (if restart? 0 gaps) owed ts now
             (.-dry-count a) (if full? (inc (.-dropped a)) (.-dropped a))
             (.-dry-ns a) (.-active-ns a)
             (cond fresh? (+ now size) full? -1 :else end))))

(defn stop
  "b when its channel closed: emptied, its counts kept. What a closing
   sender leaves to play out isn't an underrun."
  ^Buffer [^Buffer b]
  (Buffer. (.-size b) 0 0 0 0 0 0 0 0 -1 -1
           (.-dry-count b) (.-dropped b) (.-dry-ns b) (.-active-ns b) -1))

;; The frames waiting to play: a queue of Queued, in order

(defrecord Queued [^long at points])

(def no-frames clojure.lang.PersistentQueue/EMPTY)

(defn queued
  "queue with a frame of points that plays at `at`, less those that were
   over by now: the one showing stays, as it is repeated until the next."
  [queue at points now]
  (let [now (long now)]
    (loop [^clojure.lang.PersistentQueue q (conj queue (->Queued at points))]
      (let [^Queued after (second q)]
        (if (and after (<= (.-at after) now))
          (recur (pop q))
          q)))))

(defn shown
  "The points a stream's state shows at now (ns): the latest frame that is
   due of those in its buffer (nil before the first is), or without a buffer
   the newest one."
  [state now]
  (if-let [q (:queued state)]
    (let [now (long now)]
      (reduce (fn [points ^Queued f] (if (<= (.-at f) now) (.-points f) (reduced points))) nil q))
    (:points state)))

(defn lines
  "b's caption lines: what was left in it when the last frame came, and how
   often it has run dry."
  [^Buffer b]
  (let [active (.-active-ns b)
        minutes (/ (double active) 6e10)]
    [(format "buffer %.0f/%d ms left, %d frames dropped" (/ (double (.-spare b)) 1e6) (size-ms b) (.-dropped b))
     (format "ran dry %d times (%.1f a minute), %.1f%% of the time" (.-dry-count b)
             (if (pos? active) (/ (double (.-dry-count b)) minutes) 0.0)
             (if (pos? active) (/ (* 100.0 (double (.-dry-ns b))) (double active)) 0.0))]))
