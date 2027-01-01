#!/usr/bin/env bb

(ns task-board
  (:require [babashka.fs :as fs]
            [clojure.java.io]
            [clojure.java.shell :as shell]
            [clojure.string :as str])
  (:import [java.io RandomAccessFile]
           [java.security MessageDigest]))

(def lanes
  {"Backlog" "backlog"
   "Ready" "ready"
   "In Progress" "in-progress"
   "Blocked" "blocked"
   "Done" "done"})

;; BOXP-395: Review is retired and cannot be a destination. A leftover card stays
;; readable so it can be moved out rather than vanish from the board.
(def readable-lanes (assoc lanes "Review" "review" "Waiting" "waiting"))

;; BOXP-883: a Waiting card must carry exactly one wait record, which only the
;; runner's wait-reserve writes. The helper never puts a card into Waiting, but a
;; card already there can be edited in place (same lane, rev and wait:: summary)
;; or moved out like any other card.
(def card-lanes (assoc lanes "Waiting" "waiting"))

(def status->lane (into {} (map (fn [[lane status]] [status lane]) lanes)))

(def codex-request-lanes #{"Backlog" "Ready" "Blocked"})

(def section-names
  {"summary" "Summary"
   "acceptance" "Acceptance Criteria"
   "context" "Context"
   "plan" "Plan"
   "notes" "Notes"})

(defn die [message]
  (binding [*out* *err*]
    (println message))
  (System/exit 1))

(defn own-run? [id]
  (boolean (and (seq (System/getenv "CODEX_TASK_BOARD_RUN_ID"))
                (= id (System/getenv "CODEX_TASK_BOARD_TICKET")))))

(defn refuse-own-handoff!
  "BOXP-826 / BOXP-918: inside a Task Board run (CODEX_TASK_BOARD_RUN_ID and
  CODEX_TASK_BOARD_TICKET are set by the runner) the helper never writes a new
  revision of the run's own ticket. A new revision is how the runner tells the
  Owner's assignment, so any operation that would write one (an assignee
  change, a lane or status change, request-codex) is refused, whatever the
  ticket or card says: a hand edit of the ticket's assignee followed by a lane
  update can no longer be copied onto the card as the Owner's (fail-closed;
  codex review of arch#16000). The handoff goes through TASK_BOARD_HANDOFF and
  its reason, which the runner checks; the runner moves the card itself."
  [id requested new-rev?]
  (when (and new-rev? (own-run? id))
    (binding [*out* *err*]
      (println (str "refused: " id " is the ticket of this Task Board run; the run does not change its assignee or lane. "
                    "To hand the remaining work to another worker, end with TASK_BOARD_HANDOFF: " (or requested "<name>")
                    ", TASK_BOARD_HANDOFF_REASON: <reason> and TASK_BOARD_RESULT: continue; the runner checks it "
                    "(gates, the ticket's Conditions, the handoff chain limit) and moves the card itself.")))
    (System/exit 4)))

(defn new-rev []
  (str (Long/toString (System/currentTimeMillis) 36) "-" (format "%04x" (rand-int 65536))))

(defn now-date []
  (subs (.toString (java.time.LocalDate/now)) 0 10))

(defn now-timestamp []
  (.format (java.time.ZonedDateTime/now)
           (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss z")))

(defn json-escape [s]
  (-> (str s)
      (str/replace "\\" "\\\\")
      (str/replace "\"" "\\\"")
      (str/replace "\b" "\\b")
      (str/replace "\f" "\\f")
      (str/replace "\n" "\\n")
      (str/replace "\r" "\\r")
      (str/replace "\t" "\\t")))

(declare ->json)

(defn ->json [v]
  (cond
    (nil? v) "null"
    (string? v) (str "\"" (json-escape v) "\"")
    (keyword? v) (->json (name v))
    (number? v) (str v)
    (true? v) "true"
    (false? v) "false"
    (map? v) (str "{"
                  (str/join "," (map (fn [[k val]]
                                         (str (->json (name k)) ":" (->json val)))
                                       v))
                  "}")
    (sequential? v) (str "[" (str/join "," (map ->json v)) "]")
    :else (->json (str v))))

(defn print-result [opts data]
  (if (:json opts)
    (println (->json data))
    (println (pr-str data))))

(defn parse-args [args]
  (loop [xs args opts {:positionals []}]
    (if (empty? xs)
      opts
      (let [[x & more] xs]
        (case x
          "--vault" (recur (nnext xs) (assoc opts :vault (first more)))
          "--lane" (recur (nnext xs) (assoc opts :lane (first more)))
          "--title" (recur (nnext xs) (assoc opts :title (first more)))
          "--summary" (recur (nnext xs) (assoc opts :summary (first more)))
          "--summary-file" (recur (nnext xs) (assoc opts :summary (slurp (first more))))
          "--acceptance" (recur (nnext xs) (assoc opts :acceptance (first more)))
          "--acceptance-file" (recur (nnext xs) (assoc opts :acceptance (slurp (first more))))
          "--context" (recur (nnext xs) (assoc opts :context (first more)))
          "--context-file" (recur (nnext xs) (assoc opts :context (slurp (first more))))
          "--plan" (recur (nnext xs) (assoc opts :plan (first more)))
          "--plan-file" (recur (nnext xs) (assoc opts :plan (slurp (first more))))
          "--notes" (recur (nnext xs) (assoc opts :notes (first more)))
          "--notes-file" (recur (nnext xs) (assoc opts :notes (slurp (first more))))
          "--note" (recur (nnext xs) (assoc opts :note (first more)))
          "--note-file" (recur (nnext xs) (assoc opts :note (slurp (first more))))
          "--source" (recur (nnext xs) (assoc opts :source (first more)))
          "--priority" (recur (nnext xs) (assoc opts :priority (first more)))
          "--assignee" (recur (nnext xs) (assoc opts :assignee (first more)))
          "--claude-effort" (recur (nnext xs) (assoc opts :claude-effort (first more)))
          "--expected-lane" (recur (nnext xs) (assoc opts :expected-lane (first more)))
          "--expected-ticket-sha256" (recur (nnext xs) (assoc opts :expected-ticket-sha256 (first more)))
          "--repo" (recur (nnext xs) (assoc opts :repo (first more)))
          "--agent-plugins" (recur (nnext xs) (assoc opts :agent-plugins (first more)))
          "--follow-up" (recur more (assoc opts :follow-up true))
          "--parent" (recur (nnext xs) (assoc opts :parent (first more)))
          "--follow-up-key" (recur (nnext xs) (assoc opts :follow-up-key (first more)))
          "--wait-for" (recur (nnext xs) (assoc opts :wait-for (first more)))
          "--hold" (recur (nnext xs) (assoc opts :hold (first more)))
          "--dry-run" (recur more (assoc opts :dry-run true))
          "--confirm" (recur more (assoc opts :confirm true))
          "--json" (recur more (assoc opts :json true))
          (recur more (update opts :positionals conj x)))))))

(defn vault-path [opts]
  (or (:vault opts)
      (System/getenv "BOXP_OBSIDIAN_VAULT")
      "/home/boxp/Documents/obsidian-headless/BOXP"))

(defn board-path [vault]
  (fs/file vault "Boards" "Task Board.md"))

(defn tickets-dir [vault]
  (fs/file vault "Tickets"))

(defn ticket-path [vault id]
  (fs/file (tickets-dir vault) (str id ".md")))

(defn require-lane [lane]
  (when (= "Waiting" lane)
    (die (str "A card cannot be put into Waiting by hand: Waiting needs a wait record. Use "
              "`bb /opt/codex-workspace/task-board/task_board_runner.bb wait-reserve BOXP-N "
              "(--until ISO|--for BOXP-M) --assignee AGENT --by NAME` instead.")))
  (when-not (contains? lanes lane)
    (die (str "Unsupported lane: " lane ". Expected one of " (str/join ", " (keys lanes)))))
  lane)

(defn read-text [path]
  (when-not (fs/exists? path)
    (die (str "Missing file: " path)))
  (slurp (str path)))

(defn write-text! [path content]
  (fs/create-dirs (fs/parent path))
  (spit (str path) content))

(defn ticket-lock-dir []
  (fs/path (System/getProperty "java.io.tmpdir") "task-board-locks"))

(defn canonical-path-hash [path]
  (let [canonical (.getCanonicalPath (java.io.File. (str path)))
        digest (MessageDigest/getInstance "SHA-256")
        hash-bytes (.digest digest (.getBytes canonical "UTF-8"))]
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) hash-bytes)) 0 16)))

(defn retry-false-deadlock
  "Call `lock!`, again for up to `limit-ms` while it fails with a reported deadlock:
  Linux looks for fcntl lock cycles per process, so locks held by unrelated threads look
  like one (BOXP-1516, BOXP-1518; same as the runner's). Other errors are thrown at once."
  [limit-ms lock!]
  (let [deadline (+ (System/nanoTime) (* 1000000 (long limit-ms)))]
    (loop []
      (let [result (try (lock!)
                        (catch java.io.IOException e
                          (if (and (re-find #"(?i)resource deadlock" (str (.getMessage e)))
                                   (< (System/nanoTime) deadline))
                            ::reported-deadlock
                            (throw e))))]
        (if (= ::reported-deadlock result)
          (do (Thread/sleep (+ 10 (rand-int 20)))
              (recur))
          result)))))

(defn lock-channel!
  [^java.nio.channels.FileChannel channel]
  (retry-false-deadlock 60000 #(.lock channel)))

(defn with-file-lock [path f]
  (let [safe-name (str/replace (str (fs/file-name path)) #"[^a-zA-Z0-9._-]" "_")
        phash (canonical-path-hash path)
        lock-file (str (fs/path (ticket-lock-dir) (str phash "-" safe-name ".lock")))]
    (fs/create-dirs (ticket-lock-dir))
    (with-open [raf (RandomAccessFile. lock-file "rw")
                channel (.getChannel raf)]
      (let [_lock (lock-channel! channel)]
        (f)))))

(defn with-ticket-lock [ticket-path f] (with-file-lock ticket-path f))
(defn with-board-lock [board-path f] (with-file-lock board-path f))

(defn present [s]
  (when-not (str/blank? (str s)) s))

(defn parse-frontmatter [content]
  (let [lines (str/split-lines content)]
    (when-not (= "---" (first lines))
      (die "Ticket is missing frontmatter start delimiter"))
    (let [end-idx (first (keep-indexed (fn [idx line]
                                         (when (and (pos? idx) (= "---" line)) idx))
                                       lines))]
      (when-not end-idx
        (die "Ticket is missing frontmatter end delimiter"))
      {:frontmatter-lines (subvec (vec lines) 1 end-idx)
       :body-lines (subvec (vec lines) (inc end-idx))})))

(defn fm-get [fm-lines k]
  (some (fn [line]
          (when-let [[_ key value] (re-matches #"^([A-Za-z0-9_-]+):\s*(.*)$" line)]
            (when (= key k) value)))
        fm-lines))

(defn fm-set [fm-lines k value]
  (let [needle (str k ":")
        value (or value "")
        new-line (if (str/blank? value) needle (str k ": " value))
        replaced (atom false)
        out (mapv (fn [line]
                    (if (str/starts-with? line needle)
                      (do (reset! replaced true) new-line)
                      line))
                  fm-lines)]
    (if @replaced
      out
      (conj out new-line))))

(defn render-ticket [fm-lines body-lines]
  (str "---\n"
       (str/join "\n" fm-lines)
       "\n---\n"
       (str/join "\n" body-lines)
       (when-not (str/ends-with? (str/join "\n" body-lines) "\n") "\n")))

(defn ticket-id-from-path [path]
  (second (re-find #"(BOXP-\d+)\.md$" (str path))))

(defn parse-heading [body-lines]
  (some (fn [line]
          (second (re-find #"^#\s+BOXP-\d+:\s*(.+)$" line)))
        body-lines))

(defn replace-heading [body-lines id title]
  (mapv (fn [line]
          (if (re-find #"^#\s+BOXP-\d+:" line)
            (str "# " id ": " title)
            line))
        body-lines))

(defn find-section-range [body-lines section]
  (let [header (str "## " section)
        start (first (keep-indexed #(when (= %2 header) %1) body-lines))]
    (when start
      (let [end (or (first (keep-indexed (fn [idx line]
                                           (when (and (> idx start) (str/starts-with? line "## "))
                                             idx))
                                         body-lines))
                    (count body-lines))]
        [start end]))))

(defn find-replacement-range [body-lines section]
  (let [header (str "## " section)
        headers (set (map #(str "## " %) (conj (set (vals section-names)) "Conditions")))
        start (first (keep-indexed #(when (= %2 header) %1) body-lines))]
    (when start
      [start (or (first (keep-indexed (fn [idx line]
                                       (when (and (> idx start) (headers line)) idx))
                                     body-lines))
                 (count body-lines))])))

(defn replace-section [body-lines section content]
  (let [content-lines (if (str/blank? (or content ""))
                        []
                        (str/split-lines (str/trimr content)))
        new-lines (vec (concat [(str "## " section) ""] content-lines))]
    (if-let [[start end] (find-replacement-range body-lines section)]
      (do
        (doseq [line (subvec body-lines (inc start) end)
                :when (str/starts-with? line "## ")]
          (binding [*out* *err*] (println (str "Removing heading from " section ": " line))))
        (vec (concat (subvec body-lines 0 start)
                   new-lines
                   [""]
                   (subvec body-lines end))))
      (vec (concat body-lines [""] new-lines [""])))))

(defn append-note-lines [body-lines source note]
  (let [source (or source "hermes-agent")
        entry (str "- " (now-timestamp) " [" source "]: " (str/trim (or note "")))]
    (if-let [[_ end] (find-section-range body-lines "Notes")]
      (vec (concat (subvec body-lines 0 end)
                   (cond-> []
                     (not= "" (get body-lines (dec end) "")) (conj "")
                     true (conj entry))
                   (subvec body-lines end)))
      (vec (concat body-lines ["" "## Notes" "" entry])))))

(defn ticket-data [vault id]
  (let [path (ticket-path vault id)
        content (read-text path)
        {:keys [frontmatter-lines body-lines]} (parse-frontmatter content)]
    {:id id
     :path (str path)
     :frontmatter-lines frontmatter-lines
     :body-lines body-lines
     :title (parse-heading body-lines)
     :status (fm-get frontmatter-lines "status")
     :priority (fm-get frontmatter-lines "priority")
     :assignee (fm-get frontmatter-lines "assignee")
     :claude-effort (present (fm-get frontmatter-lines "claude-effort"))
     :repo (fm-get frontmatter-lines "repo")}))

(defn card-line? [line]
  (boolean (re-find #"- \[[ xX]\] \[\[Tickets/BOXP-\d+\|" line)))

(defn encode-card-title [title]
  (-> (str title)
      (str/replace "\\" "\\\\")
      (str/replace "]" "\\]")))

(defn decode-card-title [title]
  (str/replace title #"\\(.)" "$1"))

(defn parse-card [lane line]
  (when-let [[_ done id title rest] (re-find #"- \[([ xX])\] \[\[Tickets/(BOXP-\d+)\|BOXP-\d+:\s*((?:\\.|[^\]])+)\]\](.*)$" line)]
    {:id id
     :title (str/trim (decode-card-title title))
     :lane lane
     :done (= "x" (str/lower-case done))
     :status (second (re-find #"status::([^\s]+)" rest))
     :priority (second (re-find #"priority::([^\s]+)" rest))
     :assignee (second (re-find #"assignee::([^\s]+)" rest))
     :done-date (second (re-find #"done::([^\s]+)" rest))
     :rev (second (re-find #"(?:^|\s)rev::([^\s]+)" rest))
     :wait (second (re-find #"(?:^|\s)wait::([^\s]+)" rest))
     :repo (vec (map second (re-seq #"repo::([^\s]+)" rest)))
     :raw line}))

(defn board-cards [board]
  (loop [lines (str/split-lines board)
         lane nil
         cards []]
    (if (empty? lines)
      cards
      (let [line (first lines)
            heading (second (re-find #"^##\s+(.+?)\s*$" line))
            lane (if (contains? readable-lanes heading) heading lane)
            card (and lane (parse-card lane line))]
        (recur (rest lines) lane (cond-> cards card (conj card)))))))

(defn card-for [board id]
  (let [cards (filter #(= id (:id %)) (board-cards board))]
    (when (> (count cards) 1)
      (die (str "Multiple board cards found for " id)))
    (first cards)))

(defn remove-card [lines id]
  (vec (remove #(str/includes? % (str "[[Tickets/" id "|")) lines)))

(defn repo-values [repo]
  (cond
    (nil? repo) []
    (sequential? repo) (vec (remove str/blank? repo))
    :else (vec (remove str/blank? (map str/trim (str/split (str repo) #","))))))

(defn card-line [{:keys [id title lane priority assignee repo done done-date rev wait keep-rev]}]
  (let [status (or (card-lanes lane) (lanes (require-lane lane)))
        checkbox (if (or done (= lane "Done")) "x" " ")
        done-date (or done-date (when (= lane "Done") (now-date)))
        meta (cond-> [(str "status::" status)
                      (str "priority::" (or priority "medium"))]
               (seq assignee) (conj (str "assignee::" assignee))
               (seq (repo-values repo)) (into (map #(str "repo::" %) (repo-values repo)))
               ;; BOXP-883: rev:: is the identity of the wait (spec R6), so an in-place
               ;; edit of a Waiting card keeps it together with the wait:: summary.
               (and (or keep-rev (= lane "Waiting")) (seq rev)) (conj (str "rev::" rev))
               (and (= lane "Waiting") (seq wait)) (conj (str "wait::" wait)))]
    (str "- [" checkbox "] [[Tickets/" id "|" id ": " (encode-card-title title) "]] #ticket " (str/join " " meta)
         (when (and (= lane "Done") (seq done-date)) (str " done::" done-date)))))

(defn insert-card [board id card]
  (let [lane (:lane card)
        _ (when-not (contains? card-lanes lane) (require-lane lane))
        lines (remove-card (vec (str/split-lines board)) id)
        heading (str "## " lane)
        idx (first (keep-indexed #(when (= %2 heading) %1) lines))]
    (when-not idx
      (die (str "Board lane not found: " lane)))
    (let [insert-idx (if (and (< (inc idx) (count lines)) (str/blank? (get lines (inc idx))))
                       (+ idx 2)
                       (inc idx))
          out (vec (concat (subvec lines 0 insert-idx)
                           [(card-line card)]
                           (subvec lines insert-idx)))]
      (str (str/join "\n" out) "\n"))))

(defn apply-ticket-update [ticket updates]
  (let [status (:status updates)
        fm0 (:frontmatter-lines ticket)
        fm1 (reduce (fn [fm [k v]]
                      (fm-set fm k v))
                    fm0
                    (remove (fn [[_ v]] (nil? v))
                            {"status" status
                             "priority" (:priority updates)
                             "assignee" (:assignee updates)
                             "repo" (:repo updates)
                             "claude-effort" (:claude-effort updates)
                             "closed" (:closed updates)}))
        body0 (:body-lines ticket)
        body1 (if-let [title (:title updates)]
                (replace-heading body0 (:id ticket) title)
                body0)
        body2 (reduce (fn [body [k section]]
                        (let [value ((keyword k) updates)]
                          (if (some? value)
                            (replace-section body section value)
                            body)))
                      body1
                      section-names)
        body3 (if-let [note (:append-note updates)]
                (append-note-lines body2 (:note-source updates) note)
                body2)]
    (render-ticket fm1 body3)))

(defn ticket-number [id]
  (some-> id (str/replace "BOXP-" "") parse-long))

(defn next-ticket-id [vault board]
  (let [file-ids (for [p (fs/glob (tickets-dir vault) "BOXP-*.md")
                       :let [id (ticket-id-from-path p)
                             n (some-> id ticket-number)]
                       :when n]
                   n)
        board-ids (for [card (board-cards board)
                        :let [n (some-> (:id card) ticket-number)]
                        :when n]
                    n)
        ids (concat file-ids board-ids)]
    (str "BOXP-" (inc (apply max 0 ids)))))

(defn normalize-agent-plugins
  "BOXP-851: names separated by commas or spaces, written as one frontmatter line.
  Anything but a plain name is refused so the frontmatter cannot be broken."
  [value]
  (let [names (remove str/blank? (str/split (or value "") #"[,\s]+"))]
    (when (or (empty? names) (not-every? #(re-matches #"[A-Za-z0-9_-]+" %) names))
      (die (str "--agent-plugins expects names of letters, digits, - or _: " (pr-str value))))
    (str/join ", " names)))

(def claude-effort-levels ["low" "medium" "high" "xhigh" "max"])

(defn check-claude-effort
  "BOXP-1391 (vault Projects/task-board-claude-effort/spec.md): opts with
  :claude-effort checked, \"\" for none. Refused before anything is written; the
  runner checks the model when it starts the run."
  [opts assignee]
  (if-not (contains? opts :claude-effort)
    opts
    (let [value (:claude-effort opts)]
      (when-not (some #{value} (conj claude-effort-levels "none"))
        (die (str "--claude-effort expects one of " (str/join ", " claude-effort-levels) ", or none to clear it: " (pr-str value))))
      (when (and (not= "none" value) (present assignee)
                 (not (or (#{"boxp" "fable"} assignee) (str/starts-with? assignee "claude-"))))
        (die (str "--claude-effort applies to Claude assignees only, not " assignee " (Codex: use an assignee such as codex-sol-high)")))
      ;; Only the Hermes helper knows --s1-trial; here it would be ignored.
      (when (and (not= "none" value) (some #{"--s1-trial"} (:positionals opts)))
        (die "--claude-effort cannot be combined with --s1-trial"))
      (assoc opts :claude-effort (if (= "none" value) "" value)))))

(defn claude-effort-change-note
  "The Notes line of a change, or nil when the value stays the same."
  [opts ticket]
  (let [old (or (present (fm-get (:frontmatter-lines ticket) "claude-effort")) "") new (:claude-effort opts)]
    (when (and new (not= old new))
      (str "claude-effort: " (or (present old) "指定なし") " → " (or (present new) "指定なし") "（次の起動から）"))))

(defn create-ticket-content [{:keys [id title summary acceptance context plan notes priority assignee repo lane closed-date agent-plugins claude-effort]}]
  (let [status (lanes lane)]
    (str "---\n"
         "id: " id "\n"
         "type: task\n"
         "status: " status "\n"
         "priority: " (or priority "medium") "\n"
         "assignee: " (or assignee "boxp") "\n"
         "reporter: boxp\n"
         "project: BOXP\n"
         "epic:\n"
         "sprint:\n"
         "repo: " (or repo "") "\n"
         "estimate:\n"
         "created: " (now-date) "\n"
         "due:\n"
         "closed:" (when (seq closed-date) (str " " closed-date)) "\n"
         (when agent-plugins (str "agent-plugins: " agent-plugins "\n"))
         (when (present claude-effort) (str "claude-effort: " claude-effort "\n"))
         "tags:\n"
         "  - ticket\n"
         "---\n\n"
         "# " id ": " title "\n\n"
         "## Summary\n\n"
         (or summary "") "\n\n"
         "## Acceptance Criteria\n\n"
         (or acceptance "- [ ] ") "\n\n"
         "## Context\n\n"
         (or context "- 背景:\n- 関連リンク:\n- 関連ノート:") "\n\n"
         "## Plan\n\n"
         (or plan "- [ ] 調査\n- [ ] 実装または作業\n- [ ] 確認") "\n\n"
         "## Notes\n\n"
         (or notes "作業ログや判断メモを書く。") "\n")))

(defn cmd-list [opts]
  (let [vault (vault-path opts)
        board (read-text (board-path vault))
        lane (:lane opts)
        ;; Listing is reading: Waiting (and the retired Review) may be filtered on.
        _ (when (and lane (not (contains? readable-lanes lane)))
            (die (str "Unsupported lane: " lane ". Expected one of " (str/join ", " (keys readable-lanes)))))
        cards (cond->> (board-cards board)
                lane (filter #(= lane (:lane %))))]
    (print-result opts {:tickets (vec cards)})))

(defn cmd-show [opts id]
  (let [vault (vault-path opts)
        board (read-text (board-path vault))
        ticket (ticket-data vault id)
        card (card-for board id)]
    (print-result opts {:ticket (select-keys ticket [:id :path :title :status :priority :assignee :claude-effort :repo])
                        :card card})))

(defn follow-up-ticket-lock [_opts path f] (with-ticket-lock path f))

;; BOXP-1448: 委任済み作業の残課題の起票。仕様: vault Projects/task-board-follow-up/spec.md
;; このブロックは boxp/dotfiles と boxp/arch (Hermes) の helper で同じ内容にする。
(def follow-up-max-depth 3)
(def follow-up-max-unfinished 5)
(def follow-up-max-total 20)
(def follow-up-assignee-re
  #"fable|claude-(?:fable|opus|sonnet)|codex(?:-[a-z0-9.-]+)?|localllm(?:-coder)?|antigravity")

(defn refuse! [message]
  (binding [*out* *err*] (println (str "refused: " message)))
  (System/exit 4))

(defn run-ticket
  "The ticket of the Task Board run this process belongs to, when it works on that run's own vault."
  [vault]
  (let [run-vault (System/getenv "CODEX_TASK_BOARD_VAULT")]
    (when (and (present (System/getenv "CODEX_TASK_BOARD_RUN_ID")) (present run-vault)
               (= (str (fs/canonicalize vault)) (str (fs/canonicalize run-vault))))
      (present (System/getenv "CODEX_TASK_BOARD_TICKET")))))

(defn refuse-idle-create!
  "F3: a run never leaves a new ticket where nobody picks it up without saying why."
  [opts vault lane]
  (when (and (run-ticket vault) (not (:dry-run opts)) (not= "Done" lane)
             (or (= "Backlog" lane) (contains? #{nil "boxp"} (present (:assignee opts)))))
    (refuse! (str "a Task Board run does not leave a new ticket in Backlog or with boxp. "
                  "Remaining work: create --follow-up --title T --summary S [--assignee AGENT] [--wait-for BOXP-N] (Ready, with an assignee). "
                  "Only when it cannot start without the Owner: create --follow-up --hold \"REASON\" ..."))))

(defn follow-up-frontmatter
  "Frontmatter lines of a ticket, or nil when the file cannot be read as a ticket (another broken ticket never stops a create)."
  [path]
  (try
    (with-open [r (clojure.java.io/reader (str path))]
      (let [[head & more] (line-seq r)
            [fm end] (split-with #(not= "---" %) more)]
        (when (and (= "---" head) (seq end)) (vec fm))))
    (catch Exception _ nil)))

(defn follow-ups-of [vault parent]
  (vec (for [p (sort (map str (fs/glob (tickets-dir vault) "BOXP-*.md")))
             :let [id (ticket-id-from-path p)]
             :when (and id (> (ticket-number id) (ticket-number parent)))
             :let [fm (follow-up-frontmatter p)]
             :when (and fm (= parent (fm-get fm "follow_up_of")))]
         {:id id :fm fm :key (fm-get fm "follow_up_key") :hold? (= "true" (fm-get fm "follow_up_hold"))})))

(defn follow-up-depth
  "0 for a ticket that is not a follow-up itself."
  [vault id]
  (loop [id id depth 0]
    (let [fm (follow-up-frontmatter (ticket-path vault id))
          parent (some-> fm (fm-get "follow_up_of") present)]
      (if (and parent (<= depth follow-up-max-depth)) (recur parent (inc depth)) depth))))

(defn inherited-constraints
  "F8: the parent's constraints in force. Approvals are never copied."
  [ticket]
  ;; BOXP-1497/1503: lines are split into items and children as task_board_todos.bb
  ;; parse-conditions splits them (spec rule 3). A line in any other form is a constraint as
  ;; it is written, so it is copied too. A line written as an approval or a cancellation is
  ;; not, with its children; unlike the parser, a blank line does not end those children.
  (let [lines (->> (:body-lines ticket)
                   (drop-while #(not (re-matches #"## Conditions[ \t]*" %)))
                   rest
                   (take-while #(not (str/starts-with? % "## "))))]
    (:out
     (reduce
      (fn [{:keys [under] :as acc} line]
        (let [words (str/trim (str/replace line #"^\s*(?:[-*+]\s+|[-*+]$)?(?:\[.?\](?:\s+|$))?" ""))
              indented? (and under (re-find #"^\s+\S" line))]
          (cond
            (re-matches #"\s*(?:(?:[-*+]|\d+[.)])\s*)?(?:\[.?\])?\s*" line)
            (if (or indented? (= :skip under)) acc (assoc acc :under nil))
            (and indented? (not (re-find #"^\s*[-*]\s+(?:\[.?\]\s+)?CD-" line)))
            (if (or (= :skip under) (re-find #"^\s*[-*]\s*(?:由来|取消理由|取消者):" line))
              acc
              (update acc :out conj words))
            (re-find #"^CD-\d+【(?:承認|取消)】" words) (assoc acc :under :skip)
            (re-matches #"CD-\d+\s*(?:【[^】]*】)?" words) (assoc acc :under :copy)
            :else (-> acc (assoc :under :copy) (update :out conj words)))))
      {:under nil :out []}
      lines))))

(defn follow-up-context [opts parent constraints deps]
  (str (when-let [c (present (:context opts))] (str (str/trimr c) "\n"))
       "- 親票: [[Tickets/" (:id parent) "|" (:id parent) "]] の残課題\n"
       "- 承認は親票から引き継がない。実機操作・書込み・公開・外部連絡・課金・本番変更など承認が要る操作は、この票に本人の承認がない限り行わず、できる所まで進めて blocked で確認する。"
       (when (seq deps) (str "\n- 依存・排他: " (str/join ", " deps) " が終わるまで着手しない。"))
       (when-let [h (present (:hold opts))] (str "\n- 保留の理由: " (str/trim (str/replace h #"\s+" " "))))
       (when (seq constraints)
         (str "\n- 親票から引き継ぐ制約:\n" (str/join "\n" (map #(str "  - " %) constraints))))))

(defn follow-up-parent-note [id lane assignee hold deps]
  (str "残課題 [[Tickets/" id "|" id "]] を起票: " lane "・担当 " assignee
       (when (seq deps) (str "・" (str/join ", " deps) " の完了待ち"))
       (when hold (str "・保留の理由: " (str/trim (str/replace hold #"\s+" " "))))))

(defn verify-follow-up
  "F10: read both files back; nil when they agree, else what is wrong."
  [vault id lane assignee rev]
  (let [fm (follow-up-frontmatter (ticket-path vault id))
        cards (filterv #(= id (:id %)) (board-cards (read-text (board-path vault))))
        card (first cards)]
    (cond
      (nil? fm) "ticket file is not readable"
      (not= 1 (count cards)) (str (count cards) " cards on the board")
      (not= [lane assignee rev] [(:lane card) (:assignee card) (:rev card)]) "card differs from what was written"
      (not= [(lanes lane) assignee rev] (map #(fm-get fm %) ["status" "assignee" "board_rev"])) "ticket differs from what was written")))

(defn note-follow-up-on-parent! [opts vault parent-id id note]
  (let [path (ticket-path vault parent-id)]
    (follow-up-ticket-lock opts path
      (fn []
        (when-not (str/includes? (read-text path) (str "残課題 [[Tickets/" id "|"))
          (write-text! path (apply-ticket-update (ticket-data vault parent-id)
                                                 {:append-note note :note-source (or (:source opts) "task-board")})))))))

(defn existing-follow-up!
  "F5/F6: the ticket already created for this key. A card lost before the first run is put back at the same rev."
  [opts vault bpath board parent-id {:keys [id fm hold?]}]
  (let [value #(present (fm-get fm %))
        card (card-for board id)
        lane (or (:lane card) (status->lane (value "status")) (value "status"))
        assignee (or (value "assignee") "boxp")
        restore? (and (nil? card) (#{"Ready" "Backlog"} lane) (value "board_rev") (nil? (value "run_epoch")))]
    (when-not (:dry-run opts)
      (when restore?
        (write-text! bpath (insert-card board id {:id id :title (:title (ticket-data vault id)) :lane lane :priority (value "priority")
                                                  :assignee assignee :repo (value "repo") :rev (value "board_rev") :keep-rev true})))
      (note-follow-up-on-parent! opts vault parent-id id (follow-up-parent-note id lane assignee (when hold? "票に記載") nil)))
    {:action "create" :id id :existing true :card-restored (boolean restore?) :parent parent-id :lane lane :assignee assignee
     :rev (value "board_rev") :dry-run (boolean (:dry-run opts))}))

(defn cmd-create-follow-up [opts]
  (let [vault (vault-path opts)
        title (or (present (:title opts)) (die "create requires --title"))
        own (run-ticket vault)
        parent-id (or (present (:parent opts)) own (die "--follow-up requires --parent BOXP-N outside a Task Board run"))
        hold? (contains? opts :hold)
        deps (vec (distinct (remove str/blank? (map str/trim (str/split (or (:wait-for opts) "") #",")))))
        key (str/replace (str/trim (or (present (:follow-up-key opts)) title)) #"\s+" " ")
        bpath (board-path vault)
        result (atom nil)]
    (when-not (re-matches #"BOXP-\d+" parent-id) (die "--parent takes BOXP-N"))
    (when (and own (not= own parent-id)) (refuse! (str "the parent of a follow-up in this run is " own)))
    (when-not (present (:summary opts)) (die "--follow-up requires --summary: the assignee starts from it"))
    (when (and hold? (not (present (:hold opts)))) (die "--hold requires a reason"))
    (when (some #{"--s1-trial"} (:positionals opts)) (die "--follow-up cannot be combined with --s1-trial"))
    (when (contains? opts :s1-trial) (die "--follow-up cannot be combined with --s1-trial"))
    (when (and (:lane opts) (not= (:lane opts) (if hold? "Backlog" "Ready")))
      (die "--follow-up decides the lane: Ready, or Backlog with --hold"))
    (when (and hold? (not (contains? #{nil "boxp"} (present (:assignee opts))))) (die "--hold leaves the ticket with boxp; drop --assignee"))
    (when (and hold? (seq deps)) (die "--hold and --wait-for cannot be combined"))
    (when (and (contains? opts :wait-for) (empty? deps)) (die "--wait-for takes BOXP-N[,BOXP-M]"))
    (when (> (count deps) 5) (die "--wait-for takes at most 5 tickets"))
    (doseq [d deps]
      (when-not (and (re-matches #"BOXP-\d+" d) (fs/exists? (ticket-path vault d))) (die (str "--wait-for: no such ticket " d))))
    (with-board-lock bpath
      (fn []
        (let [parent (ticket-data vault parent-id)
              board (read-text bpath)
              siblings (follow-ups-of vault parent-id)]
          (if-let [found (first (filter #(= key (:key %)) siblings))]
            (reset! result (existing-follow-up! opts vault bpath board parent-id found))
            (let [lane (if hold? "Backlog" "Ready")
                  assignee (if hold? "boxp" (or (present (:assignee opts)) (present (:assignee parent))))
                  _ (when-not (or hold? (and assignee (re-matches follow-up-assignee-re assignee)))
                      (refuse! (str "a follow-up needs an agent that starts it, not " (pr-str assignee)
                                    "; give --assignee, or --hold \"REASON\" when only the Owner can start it")))
                  _ (when (and (not hold?) (>= (follow-up-depth vault parent-id) follow-up-max-depth))
                      (refuse! (str parent-id " is already " follow-up-max-depth " follow-ups deep; use --hold \"REASON\" to ask the Owner")))
                  started (remove :hold? siblings)
                  _ (when (and (not hold?) (>= (count (remove #(= "done" (fm-get (:fm %) "status")) started)) follow-up-max-unfinished))
                      (refuse! (str parent-id " already has " follow-up-max-unfinished " unfinished follow-ups; create it after one of them is done, or use --hold \"REASON\" to ask the Owner")))
                  _ (when (and (not hold?) (>= (count started) follow-up-max-total))
                      (refuse! (str parent-id " already started " follow-up-max-total " follow-ups in total; use --hold \"REASON\" to ask the Owner")))
                  opts (check-claude-effort opts assignee)
                  id (next-ticket-id vault board)
                  rev (new-rev)
                  priority (or (present (:priority opts)) (present (:priority parent)) "medium")
                  note (follow-up-parent-note id lane assignee (:hold opts) deps)
                  content (create-ticket-content (assoc opts :id id :title title :lane lane :assignee assignee :priority priority
                                                        :context (follow-up-context opts parent (inherited-constraints parent) deps)))
                  {:keys [frontmatter-lines body-lines]} (parse-frontmatter content)
                  extra (cond-> [["board_rev" rev] ["follow_up_of" parent-id] ["follow_up_key" key]]
                          hold? (conj ["follow_up_hold" "true"])
                          (System/getenv "CODEX_TASK_BOARD_RUN_ID") (conj ["follow_up_run" (System/getenv "CODEX_TASK_BOARD_RUN_ID")])
                          ;; F7: read by the runner before it picks the Ready card (Waiting spec 15).
                          (seq deps) (conj ["wait_request"
                                            (str "id=wr-" (random-uuid) ";for=" (str/join "," deps) ";assignee=" assignee
                                                 ";by=follow-up-of-" parent-id ";rev=" rev
                                                 ";at=" (.truncatedTo (java.time.Instant/now) java.time.temporal.ChronoUnit/SECONDS))]))
                  ticket (render-ticket (reduce (fn [fm [k v]] (fm-set fm k v)) frontmatter-lines extra) body-lines)]
              (when-not (:dry-run opts)
                (write-text! (ticket-path vault id) ticket)
                (write-text! bpath (insert-card board id {:id id :title title :lane lane :priority priority :assignee assignee
                                                          :repo (:repo opts) :rev rev :keep-rev true}))
                (note-follow-up-on-parent! opts vault parent-id id note))
              (let [problem (when-not (:dry-run opts) (verify-follow-up vault id lane assignee rev))]
                (reset! result (cond-> {:action "create" :id id :existing false :parent parent-id :lane lane :assignee assignee :rev rev
                                        :ticket-path (str (ticket-path vault id)) :dry-run (boolean (:dry-run opts))}
                                 (not (:dry-run opts)) (assoc :verified (nil? problem))
                                 problem (assoc :problem problem)))))))))
    (print-result opts @result)
    (when (= false (:verified @result)) (System/exit 5))))

(defn cmd-create-ticket [opts]
  (let [vault (vault-path opts)
        title (or (:title opts) (die "create requires --title"))
        opts (check-claude-effort opts (:assignee opts))
        opts (cond-> opts (contains? opts :agent-plugins) (update :agent-plugins normalize-agent-plugins))
        lane (require-lane (or (:lane opts) "Backlog"))
        _ (refuse-idle-create! opts vault lane)
        bpath (board-path vault)
        result-atom (atom nil)]
    (with-board-lock bpath
      (fn []
        (let [board (read-text bpath)
              id (next-ticket-id vault board)
              path (ticket-path vault id)
              done-date (when (= lane "Done") (now-date))
              ticket-content (create-ticket-content (assoc opts :id id :title title :lane lane :closed-date done-date))
              card {:id id :title title :lane lane :priority (:priority opts) :assignee (:assignee opts) :repo (:repo opts) :done-date done-date}
              new-board (insert-card board id card)
              result {:action "create" :id id :ticket-path (str path) :lane lane :dry-run (boolean (:dry-run opts))}]
          (when-not (:dry-run opts)
            (write-text! path ticket-content)
            (write-text! bpath new-board))
          (reset! result-atom result))))
    (print-result opts @result-atom)))

(defn sha256-hex [^String text]
  (let [digest (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes text "UTF-8"))]
    (apply str (map #(format "%02x" %) digest))))

(defn cmd-create [opts]
  (if (:follow-up opts)
    (cmd-create-follow-up opts)
    (do (when-let [flag (first (filter opts [:parent :follow-up-key :wait-for :hold]))]
          (die (str "--" (name flag) " needs --follow-up")))
        (cmd-create-ticket opts))))

(defn cmd-update [opts id]
  (let [vault (vault-path opts)
        path (ticket-path vault id)
        bpath (board-path vault)
        result-atom (atom nil)]
    (with-board-lock bpath
      (fn []
        (with-ticket-lock path
          (fn []
            (let [ticket (ticket-data vault id)
                  opts (check-claude-effort opts (or (:assignee opts) (:assignee ticket)))
                  effort-note (claude-effort-change-note opts ticket)
                  ;; Only the ticket holds the effort: the card (and its rev) is left alone.
                  ticket-only? (and (:claude-effort opts)
                                    (not-any? opts [:lane :title :priority :assignee :repo]))
                  board (read-text bpath)
                  old-card (card-for board id)
                  ;; Checked under the locks, so a caller acting on what it read
                  ;; earlier cannot overwrite a newer change (BOXP-395).
                  _ (when-let [expected (:expected-lane opts)]
                      (when (not= expected (:lane old-card))
                        (die (str "expected lane " expected " but found " (:lane old-card)))))
                  _ (when-let [expected (:expected-ticket-sha256 opts)]
                      (when (not= expected (sha256-hex (read-text path)))
                        (die "ticket changed since it was read")))
                  lane (or (some-> (:lane opts) require-lane) (:lane old-card) (status->lane (:status ticket)) "Backlog")
                  ;; BOXP-883: an edit without --lane keeps a Waiting card in Waiting.
                  status (or (card-lanes lane) (lanes (require-lane lane)))
                  _ (refuse-own-handoff! id (:assignee opts)
                                         (or (not= lane (:lane old-card))
                                             (not= status (:status ticket))
                                             (and (:assignee opts) (not= (:assignee opts) (:assignee ticket)))))
                  ;; BOXP-918: in the run's own ticket no update copies the
                  ;; ticket's assignee onto the card or drops the card's rev (a
                  ;; hand-edited assignee would look like the Owner's).
                  own? (own-run? id)
                  title (or (:title opts) (:title ticket))
                  done-date (or (present (:done-date old-card))
                                (present (fm-get (:frontmatter-lines ticket) "closed"))
                                (when (= lane "Done") (now-date)))
                  updates {:append-note effort-note :note-source (:source opts)
                           :claude-effort (when effort-note (:claude-effort opts))
                           :title (:title opts)
                           :summary (:summary opts)
                           :acceptance (:acceptance opts)
                           :context (:context opts)
                           :plan (:plan opts)
                           :notes (:notes opts)
                           :status status
                           :priority (:priority opts)
                           :assignee (:assignee opts)
                           :repo (:repo opts)
                           :closed (if (= lane "Done") done-date "")}
                  new-ticket (apply-ticket-update ticket updates)
                  card {:id id
                        :title title
                        :lane lane
                        :priority (or (:priority opts) (:priority ticket) (:priority old-card))
                        :assignee (if own? (:assignee old-card) (or (:assignee opts) (:assignee ticket) (:assignee old-card)))
                        :repo (or (:repo opts) (:repo old-card) (:repo ticket))
                        :done-date done-date
                        :rev (:rev old-card)
                        :keep-rev own?
                        :wait (:wait old-card)}
                  new-board (insert-card board id card)
                  result {:action "update" :id id :lane lane :status status :dry-run (boolean (:dry-run opts))}]
              (when-not (:dry-run opts)
                (write-text! path new-ticket)
                (when-not ticket-only? (write-text! bpath new-board)))
              (reset! result-atom result))))))
    (print-result opts @result-atom)))

(defn cmd-append-note [opts id]
  (let [vault (vault-path opts)
        note (or (:note opts) (die "append-note requires --note or --note-file"))
        path (ticket-path vault id)
        result {:action "append-note" :id id :source (or (:source opts) "hermes-agent") :dry-run (boolean (:dry-run opts))}]
    (if (:dry-run opts)
      (print-result opts result)
      (do
        (with-ticket-lock path
          (fn []
            (let [ticket (ticket-data vault id)
                  new-ticket (apply-ticket-update ticket {:append-note note :note-source (:source opts)})]
              (write-text! path new-ticket))))
        (print-result opts result)))))

(defn cmd-request-codex [opts id]
  (let [vault (vault-path opts)
        lane (require-lane (or (:lane opts) (die "request-codex requires --lane")))
        note (or (:note opts) (die "request-codex requires --note or --note-file"))
        path (ticket-path vault id)
        bpath (board-path vault)
        result-atom (atom nil)]
    (when-not (contains? codex-request-lanes lane)
      (die "request-codex lane must be one of Backlog, Ready, or Blocked"))
    (with-board-lock bpath
      (fn []
        (with-ticket-lock path
          (fn []
            (let [ticket (ticket-data vault id)
                  _ (refuse-own-handoff! id "codex" true)
                  board (read-text bpath)
                  old-card (card-for board id)
                  status (lanes lane)
                  new-ticket (apply-ticket-update ticket {:status status
                                                          :assignee "codex"
                                                          :closed ""
                                                          :append-note note
                                                          :note-source (or (:source opts) "codex request")})
                  card {:id id
                        :title (:title ticket)
                        :lane lane
                        :priority (or (:priority ticket) (:priority old-card) "medium")
                        :assignee "codex"
                        :repo (or (:repo ticket) (:repo old-card))}
                  new-board (insert-card board id card)
                  result {:action "request-codex" :id id :lane lane :status status :assignee "codex" :dry-run (boolean (:dry-run opts))}]
              (when-not (:dry-run opts)
                (write-text! path new-ticket)
                (write-text! bpath new-board))
              (reset! result-atom result))))))
    (print-result opts @result-atom)))

(defn cmd-delete [opts id]
  (when-not (or (:dry-run opts) (:confirm opts))
    (die "delete requires --dry-run or --confirm"))
  (when (and (:dry-run opts) (:confirm opts))
    (die "delete cannot combine --dry-run and --confirm"))
  (let [vault (vault-path opts)
        path (ticket-path vault id)
        bpath (board-path vault)
        result-atom (atom nil)]
    (with-board-lock bpath
      (fn []
        (with-ticket-lock path
          (fn []
            (let [board (read-text bpath)
                  card (card-for board id)
                  new-board (str (str/join "\n" (remove-card (vec (str/split-lines board)) id)) "\n")
                  result {:action "delete" :id id :ticket-path (str path) :card card :dry-run (boolean (:dry-run opts))}]
              (when (and (:confirm opts) (not (:dry-run opts)))
                (fs/delete-if-exists path)
                (write-text! bpath new-board))
              (reset! result-atom result))))))
    (print-result opts @result-atom)))

(defn usage []
  (die "Usage: task-board.bb <list|show|create|update|append-note|request-codex|delete> [args]"))

(defn root-user? []
  (let [uid (try
              (let [{:keys [exit out]} (shell/sh "id" "-u")
                    value (str/trim out)]
                (when (and (zero? exit) (re-matches #"[0-9]+" value)) value))
              (catch Exception _ nil))]
    (if uid
      (boolean (re-matches #"0+" uid))
      (= "root" (System/getProperty "user.name")))))

(defn guard-root-write! [cmd]
  (when (and (#{"create" "update" "append-note" "request-codex" "delete"} cmd)
             (root-user?))
    (die (str "Root cannot run Task Board write commands (including --dry-run). Use:\n"
              "kubectl -n hermes-agent exec deploy/hermes-agent -c hermes-agent -- /command/s6-setuidgid hermes bb /opt/data/skills/note-taking/obsidian-task-board/bin/task-board.bb <command> ..."))))

(defn -main [& args]
  (guard-root-write! (first args))
  (let [cmd (first args)
        opts (parse-args (rest args))
        id (first (:positionals opts))]
    (case cmd
      "list" (cmd-list opts)
      "show" (cmd-show opts (or id (die "show requires ticket id")))
      "create" (cmd-create opts)
      "update" (cmd-update opts (or id (die "update requires ticket id")))
      "append-note" (cmd-append-note opts (or id (die "append-note requires ticket id")))
      "request-codex" (cmd-request-codex opts (or id (die "request-codex requires ticket id")))
      "delete" (cmd-delete opts (or id (die "delete requires ticket id")))
      (usage))))

(apply -main *command-line-args*)
