(ns actions.osx
  (:require [clojure.string :as str]
            [actions :as a]
            [display :as d]
            [facts :as f]
            [outcome :as o]
            [utils.defaults :as defaults]
            [utils.sh :as sh]))

(defmethod a/requires :osx/defaults [_] nil)

(defn- xml-escape [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")))

(defn value->plist-xml
  "Convert any Clojure value to plist XML"
  [v]
  (cond
    (map? v)     (str "<dict>"
                      (apply str (for [[k val] v]
                                   (str "<key>" (name k) "</key>"
                                        (value->plist-xml val))))
                      "</dict>")
    (vector? v)  (str "<array>"
                      (apply str (map value->plist-xml v))
                      "</array>")
    (string? v)  (str "<string>" (xml-escape v) "</string>")
    (int? v)     (str "<integer>" v "</integer>")
    (float? v)   (str "<real>" v "</real>")
    (boolean? v) (if v "<true/>" "<false/>")
    :else        (str "<string>" (xml-escape v) "</string>")))

(defn map->plist-xml
  "Convert a Clojure map to plist XML string for use with defaults -array"
  [m]
  (value->plist-xml m))

(defn- ->defaults-type [value]
  (cond
    (boolean? value) "-bool"
    (int? value) "-int"
    (float? value) "-float"
    (vector? value) "-array"
    (map? value) "-dict"
    :else "-string"))

(defn- ->defaults-args
  "Convert a value to the appropriate arguments for defaults command"
  [value]
  (cond
    (vector? value) (mapv #(if (map? %) (map->plist-xml %) (str %)) value)
    (map? value) (vec (mapcat (fn [[k v]] [(name k) (str v)]) value))
    :else [value]))

(defn- set-default [opts config-name domain key value]
  (let [type-flag (->defaults-type value)
        cmd (into ["defaults" "write" domain (name key) type-flag] (->defaults-args value))
        {:keys [exit err]} (a/exec! opts cmd)]
    {:action [:osx/defaults config-name]
     :label (str domain " " (name key) " = " value)
     :status (if (zero? exit) :ok :error)
     :message err}))

(defn- defaults-value-matches?
  "Compare expected value against `defaults read` output string."
  [expected actual-str]
  (let [actual (str/trim actual-str)]
    (cond
      (boolean? expected) (= (if expected "1" "0") actual)
      (int? expected)     (= expected (parse-long actual))
      (float? expected)   (= expected (parse-double actual))
      (string? expected)  (= expected actual)
      ;; complex types (arrays, dicts) are compared via read-domain in the check
      :else               true)))

(defn- normalize-plist
  "Convert declared plist-typed values (maps inside arrays, written via
   value->plist-xml) to the shape utils.defaults/read-domain returns:
   keyword keys become strings, scalar types are preserved."
  [v]
  (cond
    (map? v)    (into {} (map (fn [[k val]] [(name k) (normalize-plist val)])) v)
    (vector? v) (mapv normalize-plist v)
    :else       v))

(defn normalize-written
  "Mirror what set-default writes so declared complex values can be compared
   against read-domain output: top-level dict values and array scalars are
   written as strings; maps inside arrays keep their plist types."
  [value]
  (cond
    (map? value)    (into {} (map (fn [[k v]] [(name k) (str v)])) value)
    (vector? value) (mapv (fn [e] (if (map? e) (normalize-plist e) (str e))) value)
    :else           value))

(defn- settings-of [opts]
  (or (:settings opts) {(:key opts) (:value opts)}))

(defn- complex? [value]
  (or (map? value) (vector? value)))

(defmethod a/queries :osx/defaults [_ declared]
  (into #{}
        (mapcat (fn [[_ {:keys [domain] :as opts}]]
                  (for [[k value] (settings-of opts)]
                    (if (complex? value)
                      [:osx :domain domain]
                      [:osx :read domain (name k)]))))
        declared))

(defn listed-shells
  [text]
  (into #{}
        (comp (map str/trim)
              (remove #(or (str/blank? %) (str/starts-with? % "#"))))
        (str/split-lines text)))

(defn user-shell
  [dscl-out]
  (second (re-find #"(?m)^UserShell: (.+)$" dscl-out)))

(defmethod a/run-query :osx [[_ what domain k]]
  (case what
    :domain (defaults/read-domain domain)
    :read (sh/query! "osx/defaults check" {:continue true}
                     ["defaults" "read" domain k])
    :shells (listed-shells (slurp "/etc/shells"))
    :login-shell (user-shell
                  (:out (sh/query! "osx/login-shell check" {:continue true}
                                   ["dscl" "." "-read" (str "/Users/" (System/getProperty "user.name")) "UserShell"])))))

(defmethod a/check :osx/defaults [_ _key {:keys [domain] :as opts} facts]
  (reduce (fn [acc [k value]]
            (if (complex? value)
              (if (= (normalize-written value) (get (f/value facts [:osx :domain domain]) (name k)))
                acc
                (reduced (o/drift :wrong)))
              (let [{:keys [exit out]} (f/value facts [:osx :read domain (name k)])]
                (cond
                  (not (zero? exit))                       (reduced (o/drift :wrong))
                  (not (defaults-value-matches? value out)) (reduced (o/drift :wrong))
                  :else                                    acc))))
          o/satisfied
          (settings-of opts)))

(defmethod a/install! :osx/defaults [_ opts items _facts]
  (d/section "Setting OSX defaults"
             (for [[config-name cfg] items
                   :let [domain (:domain cfg)
                         settings (or (:settings cfg)
                                      {(:key cfg) (:value cfg)})
                         results (mapv (fn [[key value]]
                                         (set-default opts config-name domain key value))
                                       settings)
                         failed (first (filter #(= :error (:status %)) results))]]
               ;; Return one aggregate result per config-name
               (if failed
                 (assoc failed :label (name config-name))
                 {:action [:osx/defaults config-name]
                  :label (name config-name)
                  :status :ok}))))

(defmethod a/requires :osx/shells [_] nil)

(defmethod a/queries :osx/shells [_ _declared] #{[:osx :shells]})

(defmethod a/check :osx/shells [_ path _opts facts]
  (if (contains? (f/value facts [:osx :shells]) path)
    o/satisfied
    (o/drift :missing)))

(defmethod a/install! :osx/shells [_ opts items _facts]
  (a/simple-install :osx/shells opts "Listing shells in /etc/shells"
                    (fn [path _] path)
                    (fn [path _] ["sudo" "sh" "-c" "[ -z \"$(tail -c1 /etc/shells)\" ] || echo >> /etc/shells; printf '%s\\n' \"$1\" >> /etc/shells" "sh" path])
                    items))

(defmethod a/requires :osx/login-shell [_] nil)

(defmethod a/singular? :osx/login-shell [_] true)

(defmethod a/queries :osx/login-shell [_ _declared] #{[:osx :login-shell]})

(defmethod a/check :osx/login-shell [_ path _opts facts]
  (if (= path (f/value facts [:osx :login-shell]))
    o/satisfied
    (o/drift :wrong)))

(def ^:private log-out-advice
  "Log out of macOS and back in: GUI apps inherit SHELL from the login session, so restarting them isn't enough.")

(defmethod a/install! :osx/login-shell [_ opts items _facts]
  (d/section "Setting the login shell"
             (for [[path _] items
                   :let [{:keys [exit err]} (a/exec! opts ["chsh" "-s" path])]]
               (if (zero? exit)
                 {:action [:osx/login-shell path]
                  :label path
                  :status :ok
                  :message err
                  :detail [log-out-advice]}
                 {:action [:osx/login-shell path]
                  :label path
                  :status :error
                  :message err}))))
