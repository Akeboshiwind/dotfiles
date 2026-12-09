(ns hooks-test
  (:require [clojure.test :refer [deftest testing is]]
            [babashka.fs :as fs]
            [babashka.process :refer [shell]]
            [clojure.edn :as edn]))

(def ^:private repo (str (fs/cwd)))

;; Built at runtime so this file is not itself a finding.
(def ^:private tailscale-key (str "tskey-" "auth-" "k8s7d6f5g4CNTRL-" "9x8c7v6b5n4m3q2w1e0r9t8y7u6i5o4p"))
(def ^:private bearer-header (str "{\"Authorization\": \"Bearer " "abcdef0123456789abcdef0123456789\"}\n"))

(defn- sh [dir & args]
  (apply shell {:dir dir :out :string :err :string :continue true} args))

(defn- commit-attempt
  "Stage `content` as `file` in a fresh repo wired like this one, and try to commit it."
  [file content]
  (let [dir (str (fs/create-temp-dir {:prefix "hooks-test-"}))]
    (try
      (sh dir "git" "init" "-q")
      (sh dir "git" "config" "user.email" "t@example.com")
      (sh dir "git" "config" "user.name" "t")
      (fs/create-dirs (fs/path dir "hooks"))
      (fs/copy (fs/path repo "hooks" "pre-commit") (fs/path dir "hooks" "pre-commit"))
      (fs/copy (fs/path repo ".betterleaks.toml") (fs/path dir ".betterleaks.toml"))
      (sh dir "git" "config" "core.hooksPath" "hooks")
      (spit (str (fs/path dir file)) content)
      (sh dir "git" "add" file)
      (:exit (sh dir "git" "commit" "-q" "-m" "x"))
      (finally (fs/delete-tree dir)))))

(deftest pre-commit-hook-test
  (when (fs/which "betterleaks")
    (testing "a staged Authorization header blocks the commit"
      (is (pos? (commit-attempt "settings.json" bearer-header))))

    (testing "a staged Tailscale key blocks the commit"
      (is (pos? (commit-attempt "notes.txt" tailscale-key))))

    (testing "a clean file commits"
      (is (zero? (commit-attempt "notes.txt" "nothing secret here\n"))))

    (testing "secrets.edn is never flagged: its plaintext is the secret store"
      (is (zero? (commit-attempt "secrets.edn" (str "{:ts \"" tailscale-key "\"}\n")))))))

(deftest git-manifest-installs-hooks-test
  (let [m (edn/read-string (slurp (str (fs/path repo "cfg" "git" "manifest.edn"))))]
    (testing "betterleaks is installed"
      (is (contains? (:pkg/brew m) :betterleaks)))

    (testing "core.hooksPath is set once betterleaks is there"
      (is (= #{[:pkg/brew :betterleaks]}
             (get-in m [:pkg/script :repo-hooks :dep/requires]))))))
