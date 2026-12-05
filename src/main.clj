(ns main
  (:require [actions :as a]
            [clojure.string :as str]
            [manifest :as m]
            [plan :as p]
            [execute :as e]
            [cache :as c]
            [display :as d]
            [graph :as g]
            [check :as chk]
            [facts :as f]
            [status :as s]
            [stored-plan :as sp]))

(defn- format-graph-errors [errors]
  (let [{:keys [cycles missing undeclared duplicates]} errors]
    (str "Dependency graph errors:\n"
         (when (seq cycles)
           (str "  Cycles: " (pr-str cycles) "\n"))
         (when (seq missing)
           (str "  Missing providers: " (pr-str missing) "\n"))
         (when (seq undeclared)
           (str "  Undeclared dependencies: " (pr-str undeclared) "\n"))
         (when (seq duplicates)
           (str "  Duplicate providers: " (pr-str duplicates) "\n")))))

(defn- format-validation-errors [errors]
  (str "Validation errors:\n"
       (->> errors
            (map (fn [{:keys [action key error]}]
                   (str "  " (name action) " " (name key) ": " error)))
            (str/join "\n"))))

(defn- print-help []
  (println "Usage: syn [:<action>] [--apply] [--fresh]")
  (println "")
  (println "Options:")
  (println "  :<action>   Run only this action type (e.g., :pkg/brew, :fs/symlink)")
  (println "  --apply     Apply changes (default is plan-only)")
  (println "  --plan      Show what's installed, missing, and outdated (default)")
  (println "  --fresh     With --apply: ignore the stored plan and check live")
  (println "  --show      Re-display the last stored plan and its status (no checks)")
  (println "  --manifest  Print the merged manifest, marking what plugins contribute")
  (println "  --help      Show this help message")
  (println "")
  (println "Examples:")
  (println "  syn              Show status of all items (and store the plan)")
  (println "  syn --apply      Apply the stored plan (run `syn` first)")
  (println "  syn --apply --fresh  Check live and apply, ignoring any stored plan")
  (println "  syn --show       Re-show the last stored plan (spent? expired?)")
  (println "  syn :pkg/brew    Show status of brew packages")
  (println "  syn :pkg/brew --apply  Apply the stored plan for brew packages"))

(defn- parse-args
  "Parse CLI args. Returns {:action keyword-or-nil :plan-mode bool :apply-mode bool
   :fresh bool :help bool}"
  [args]
  (reduce (fn [acc arg]
            (cond
              (= arg "--help") (assoc acc :help true)
              (= arg "--plan") (assoc acc :plan-mode true)
              (= arg "--apply") (assoc acc :apply-mode true)
              (= arg "--fresh") (assoc acc :fresh true)
              (= arg "--show") (assoc acc :show true)
              (= arg "--manifest") (assoc acc :manifest true)
              (str/starts-with? arg ":") (assoc acc :action (keyword (subs arg 1)))
              :else acc))
          {:action nil :plan-mode false :apply-mode false :fresh false :show false :manifest false :help false}
          args))

(defn- filter-action-graph
  "Filter an ActionGraph to only include actions of the given type
   plus their transitive dependencies."
  [ag plan action]
  (let [filtered-order (g/filter-order plan (:order ag) action)
        needed (set filtered-order)]
    (-> ag
        (assoc :order filtered-order)
        (update :nodes select-keys needed))))

(defn- prepare-live
  "Build the plan, filter by scope, and run the live check phase. Returns
   {:checked ActionGraph :symlinks map :errors seq-or-nil}. Exits if a scoped
   run resolves to no actions. This is the expensive path — it queries package
   managers for each action's live state."
  [entries cache action]
  (let [{:keys [plan origin symlinks errors]} (p/build! entries cache)
        ag (g/with-origin (g/build-action-graph plan) origin)
        ag (if action (filter-action-graph ag plan action) ag)]
    (when (and action (empty? (:order ag)))
      (println "No actions found for action" action)
      (System/exit 1))
    {:checked (chk/run-checks ag (f/gather {} (chk/queries ag)))
     :symlinks symlinks
     :errors (seq (concat (m/validate-secrets) errors))}))

(defn- save-after-apply!
  "Persist the cache after an apply: refresh symlink ownership from what the run
   observed, and spend the stored plan so it can never be replayed against the
   world this apply just changed (spec: SpendStoredPlanOnApply). Uses the live
   *cache* atom, which install! has updated with script records."
  [pre-cache executed symlinks]
  (c/save-cache!
    (-> @a/*cache*
        (update :pinned-root #(or % (m/root)))
        (assoc :symlinks (e/recordable-symlinks executed symlinks (get pre-cache :symlinks {})))
        (update :stored-plan #(when % (sp/spend %))))))

(defn- run-plan!
  "Plan mode: show the plan, then capture the checked plan to the cache so a
   following apply can replay it (spec: PersistCheckedPlan). Writes only the
   :stored-plan key — nothing else on the machine changes."
  [entries cache action identity]
  (let [{:keys [checked symlinks errors]} (prepare-live entries cache action)]
    (s/show-validation-errors errors)
    (s/show-plan checked)
    (c/save-cache!
      (assoc cache :stored-plan
             (sp/capture {:plan {:graph checked :symlinks symlinks :errors errors}
                          :manifest-identity identity
                          :scope action
                          :now (System/currentTimeMillis)})))))

(defn- run-fresh-apply!
  "Apply with --fresh: check live and apply, ignoring any stored plan (spec:
   Run.fresh). This is the classic behaviour, and the way to apply on a fresh
   checkout or after editing the manifest."
  [entries cache action]
  (let [{:keys [checked symlinks errors]} (prepare-live entries cache action)]
    (d/end-spinner-block!)
    (when errors
      (println (format-validation-errors errors))
      (System/exit 1))
    (println "Applying configurations...")
    (save-after-apply! cache (e/execute-plan checked) symlinks)))

(defn- run-replay-apply!
  "Apply by replaying a valid stored plan (spec: ReplayStoredPlan): execute the
   captured checked graph without re-assembling or re-checking. Validation
   errors captured at plan time still block the apply (spec: ApplyGate)."
  [cache]
  (let [{:keys [graph symlinks errors]} (:plan (:stored-plan cache))]
    (when (seq errors)
      (println (format-validation-errors errors))
      (System/exit 1))
    (println "Applying stored plan...")
    (save-after-apply! cache (e/execute-plan graph) symlinks)))

(defn- run-apply!
  "Route an apply to the fresh, replay or refuse path (spec: Run.fresh,
   ReplayStoredPlan, ApplyWithoutValidPlanAborts)."
  [entries cache action fresh]
  (if fresh
    (run-fresh-apply! entries cache action)
    (let [identity (sp/manifest-identity entries cache)
          source (sp/plan-source {:fresh? false
                                  :stored-plan (:stored-plan cache)
                                  :manifest-identity identity
                                  :scope action
                                  :now (System/currentTimeMillis)
                                  :ttl-ms sp/default-ttl-ms})]
      (case source
        :replay (run-replay-apply! cache)
        :refuse (do
                  (println (str "No valid plan for `syn"
                                (when action (str " " action))
                                " --apply`."))
                  (println (str "       Run `syn"
                                 (when action (str " " action))
                                 "` first to create a plan, or add --fresh to check live."))
                  (System/exit 1))))))

(defn- run-show!
  "Show mode (--show): re-render the last captured plan with a status banner,
   reading only the cache (spec: rule ShowStoredPlan, surface StoredPlanReport).
   No live checks, no writes — not even the plan cache. Reads the repository
   cheaply to compute the current identity for the staleness check, but tolerates
   a manifest that won't assemble (undefined secret, path escape): it still
   renders the captured plan, reports staleness as indeterminate, and surfaces how
   the manifest is broken. Ignores any scope arg — it renders the plan as captured."
  [cache]
  (if-let [stored (:stored-plan cache)]
    (let [{:keys [identity error]}
          (try {:identity (sp/manifest-identity (m/load-manifest) cache)}
               (catch clojure.lang.ExceptionInfo e {:error (ex-message e)})
               (catch Exception e {:error (ex-message e)}))]
      (s/show-stored-status
        (sp/status stored {:manifest-identity identity
                           :now (System/currentTimeMillis)
                           :ttl-ms sp/default-ttl-ms})
        sp/default-ttl-ms
        error)
      (println)
      (s/show-plan (:graph (:plan stored))))
    (println "No stored plan to show — run `syn` first.")))

(defn -main
  "Main entry point for the dotfile manager.
   Loads manifest, then shows the stored plan (--show), applies it (replaying a
   valid stored plan or checking live under --fresh), or shows-and-stores a fresh
   plan (plan mode, the default)."
  [& args]
  (let [{:keys [action apply-mode fresh show manifest help]} (parse-args args)]
    (when help
      (print-help)
      (System/exit 0))
    (try
      (let [cache (c/load-cache)
            _ (reset! a/*cache* cache)]
        (if show
          ;; Show loads the manifest itself, tolerating one that won't assemble.
          (run-show! cache)
          ;; Plan and apply need the manifest; a broken one aborts here (caught below).
          (let [entries (m/load-manifest)]
            (cond
              manifest (let [{:keys [merged origin]} (p/assemble entries cache)]
                         (run! println (s/manifest-lines merged origin)))
              apply-mode (run-apply! entries cache action fresh)
              :else (run-plan! entries cache action (sp/manifest-identity entries cache))))))
      (catch clojure.lang.ExceptionInfo e
        (let [data (ex-data e)]
          (cond
            (or (:missing data) (:undeclared data) (:cycles data) (:duplicates data))
            (println (format-graph-errors data))

            (:singular data)
            (println "ERROR:" (ex-message e))

            (str/includes? (ex-message e) "Path escapes")
            (println "ERROR:" (ex-message e) "\n      " (pr-str data))

            (str/includes? (ex-message e) "Secret not found")
            (do
              (println "ERROR:" (ex-message e))
              (println (if (:encrypted data)
                         "       Unlock it with git-crypt, or check the git-crypt filters in .git/config."
                         "       Add it to secrets.edn (or set it to :secret/disabled).")))

            :else (throw e)))
        (System/exit 1))
      (catch Exception e
        (if (str/includes? (str (type e)) "EOF")
          (do
            (println "")
            (println "ERROR: Cache file is corrupt:" c/cache-file)
            (println "       Parse error:" (ex-message e))
            (println "       Delete the cache file and re-run.")
            (System/exit 1))
          (throw e))))))
