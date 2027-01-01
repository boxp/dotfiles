#!/usr/bin/env bb
(require '[clojure.java.shell :refer [sh]] '[clojure.string :as str] '[babashka.fs :as fs])
(def bin (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))) "/obsidian-task-board/bin/task-board.bb"))
(def tmpdir (str (fs/create-temp-dir)))
(try
  (fs/create-dirs (str tmpdir "/Boards"))
  (fs/create-dirs (str tmpdir "/Tickets"))
  (spit (str tmpdir "/Boards/Task Board.md") "# Task Board\n\n## Ready\n\n- [ ] [[Tickets/BOXP-1|BOXP-1: Test]] #ticket status::ready priority::medium assignee::codex\n")
  (let [path (str tmpdir "/Tickets/BOXP-1.md")
        header "---\nid: BOXP-1\nstatus: ready\npriority: medium\nassignee: codex\nclosed:\n---\n\n# BOXP-1: Test\n\n"
        sections [["summary" "Summary"] ["acceptance" "Acceptance Criteria"] ["context" "Context"] ["plan" "Plan"] ["notes" "Notes"]]]
    (doseq [[option title] sections]
      (let [before (str header "## " title "\n\n古い\n\n## 旧見出し\n\n旧本文\n\n")
            after "## Conditions\n\n- 保存\n\n## Notes\n\n記録\n## 記録内見出し\n内容\n"
            after (if (= title "Notes") "" after)
            expected (str header "## " title "\n\n新しい\n## 新見出し\n新本文\n" (if (empty? after) "" "\n") after)]
        (spit path (str before after))
        (let [result (sh bin "update" "BOXP-1" "--vault" tmpdir (str "--" option) "新しい\n## 新見出し\n新本文")]
          (assert (zero? (:exit result)) (pr-str result))
          (assert (= expected (slurp path)) (str option " expected=" (pr-str expected) " actual=" (pr-str (slurp path))))
          (assert (str/includes? (:err result) "## 旧見出し") (str option " did not report removed heading")))))
    (spit path (str header "## Summary\n\n旧\n\n## Conditions\n\n保存\n"))
    (let [f (str tmpdir "/summary.txt")]
      (spit f "新\n## 新見出し\n内容")
      (assert (zero? (:exit (sh bin "update" "BOXP-1" "--vault" tmpdir "--summary-file" f))))
      (assert (= (str header "## Summary\n\n新\n## 新見出し\n内容\n\n## Conditions\n\n保存\n") (slurp path)))))
  (println "section-update: ok")
  (finally (fs/delete-tree tmpdir)))
