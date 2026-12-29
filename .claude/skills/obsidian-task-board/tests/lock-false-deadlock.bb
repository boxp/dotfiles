#!/usr/bin/env bb
;; BOXP-1518: Linux looks for fcntl lock cycles per process, not per thread, so the helper
;; could end with "Resource deadlock would occur" although every thread could go on.
;; Spec: vault Projects/task-board-gate-budget/spec.md ("lock の待ち").
;;
;; "runner": one thread writes the ticket (holds its lock), another waits for the board lock.
;; "helper": holds the board lock, as `update` does, and then asks for the ticket lock.
;; Both use the helper's own lock functions. The order is fixed by files, because the helper
;; itself leaves too little time between its two locks for the runner to start waiting.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def self (str (fs/canonicalize *file*)))
(def helper (str (fs/path (fs/parent (fs/parent self)) "bin" "task-board.bb")))

(defn wait-for [what pred]
  (let [end (+ (System/currentTimeMillis) 20000)]
    (loop []
      (cond (pred) true
            (> (System/currentTimeMillis) end) (throw (ex-info (str "timed out waiting for " what) {}))
            :else (do (Thread/sleep 10) (recur))))))

(defn blocked-on-lock?
  "Read with cat: Babashka's slurp gets EINVAL on /proc/locks."
  [pid]
  (some #(re-find (re-pattern (str "-> POSIX\\s+ADVISORY\\s+WRITE\\s+" pid "\\s")) %)
        (str/split-lines (:out (p/sh "cat" "/proc/locks")))))

(defn run-role [role dir]
  (let [main-call "(apply -main *command-line-args*)"
        source (slurp helper)
        _ (when-not (str/includes? source main-call) (throw (ex-info "the helper's last form changed" {})))
        _ (load-string (str/replace source main-call ""))
        board-lock (partial (resolve 'task-board/with-board-lock) (fs/file dir "Boards" "Task Board.md"))
        ticket-lock (partial (resolve 'task-board/with-ticket-lock) (fs/file dir "Tickets" "BOXP-1.md"))
        signal (fn [n] (fs/file dir n))
        signalled? (fn [n] (fs/exists? (signal n)))
        signal! (fn [n v] (let [tmp (signal (str n ".tmp"))] (spit tmp (str v)) (fs/move tmp (signal n))))]
    (case role
      "runner" (let [writer (future (ticket-lock (fn []
                                                   (signal! "ticket-held" "")
                                                   (wait-for "the helper asking for the ticket" #(signalled? "helper-asks"))
                                                   ;; Long enough that the helper has to wait.
                                                   (Thread/sleep 500))))
                     creator (future (wait-for "both first locks" #(and (signalled? "ticket-held") (signalled? "board-held")))
                                     (signal! "runner-pid" (.pid (java.lang.ProcessHandle/current)))
                                     (board-lock (constantly nil)))]
                 @writer @creator)
      "helper" (board-lock (fn []
                             (signal! "board-held" "")
                             (wait-for "the runner's pid" #(signalled? "runner-pid"))
                             (wait-for "the runner blocked on the board" #(blocked-on-lock? (slurp (signal "runner-pid"))))
                             (signal! "helper-asks" "")
                             (ticket-lock (constantly nil)))))))

(let [[role dir] *command-line-args*]
  (if role
    (try (run-role role dir)
         (println "ok")
         (System/exit 0)
         (catch Throwable e (println (str e)) (System/exit 1)))
    (let [dir (str (fs/create-temp-dir {:prefix "helper-false-deadlock-"}))
          roles ["helper" "runner"]
          results (try
                    (->> roles
                         (mapv #(p/process {:out :string :err :string} "bb" (str "-Djava.io.tmpdir=" dir) self % dir))
                         (mapv deref))
                    (finally (fs/delete-tree dir)))
          ok? #(and (zero? (:exit %)) (= "ok" (str/trim (:out %))))]
      (doseq [[r result] (map vector roles results)]
        (println (str (if (ok? result) "PASS: " "FAIL: ") r " gets both locks although the kernel reports a cycle"
                      (when-not (ok? result) (str " " (select-keys result [:exit :out :err]))))))
      (System/exit (if (every? ok? results) 0 1)))))
