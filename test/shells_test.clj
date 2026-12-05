(ns shells-test
  (:require [clojure.test :refer [deftest testing is]]
            [actions :as a]
            [actions.osx :as osx]
            [outcome :as o]
            [plan :as p]
            [registry]
            [support]))

(def ^:private fish "/opt/homebrew/bin/fish")

(defn- check [listed]
  (a/check :osx/shells fish {} (support/facts-of {[:osx :shells] listed})))

(deftest shells-queries-test
  (is (= #{[:osx :shells]} (a/queries :osx/shells {fish {}}))))

(deftest shells-check-test
  (testing "the path listed → satisfied"
    (is (o/satisfied? (check #{"/bin/zsh" fish}))))

  (testing "the path not listed → drift"
    (is (o/drift? (check #{"/bin/zsh"})))))

(deftest listed-shells-test
  (testing "each line is one shell; comments and blank lines are none"
    (is (= #{"/bin/zsh" fish}
           (osx/listed-shells (str "# List of acceptable shells\n"
                                   "# " fish "\n"
                                   "\n"
                                   "/bin/zsh\n"
                                   fish "\n")))))

  (testing "a line only beginning with the path is not it"
    (is (not (contains? (osx/listed-shells (str fish "-beta\n")) fish)))))

(deftest shells-install-test
  (let [calls (atom [])]
    (with-redefs [a/exec! (fn [_ cmd] (swap! calls conj cmd) {:exit 0})]
      (with-out-str (doall (a/install! :osx/shells {} {fish {}} {}))))
    (testing "appends the path to /etc/shells as root on a line of its own, passing it as an argument rather than splicing it into the script"
      (is (= [["sudo" "sh" "-c" "[ -z \"$(tail -c1 /etc/shells)\" ] || echo >> /etc/shells; printf '%s\\n' \"$1\" >> /etc/shells" "sh" fish]]
             @calls)))))

(defn- check-login-shell [current]
  (a/check :osx/login-shell fish {} (support/facts-of {[:osx :login-shell] current})))

(deftest login-shell-queries-test
  (is (= #{[:osx :login-shell]} (a/queries :osx/login-shell {fish {}}))))

(deftest login-shell-check-test
  (testing "the login shell is the path → satisfied"
    (is (o/satisfied? (check-login-shell fish))))

  (testing "another login shell → drift"
    (is (o/drift? (check-login-shell "/bin/zsh"))))

  (testing "no login shell read → drift"
    (is (o/drift? (check-login-shell nil)))))

(deftest user-shell-test
  (testing "dscl's UserShell attribute is the login shell"
    (is (= "/bin/zsh" (osx/user-shell "UserShell: /bin/zsh\n"))))

  (testing "output without the attribute is no login shell"
    (is (nil? (osx/user-shell "No such key: UserShell\n")))))

(deftest login-shell-install-test
  (let [calls (atom [])]
    (with-redefs [a/exec! (fn [_ cmd] (swap! calls conj cmd) {:exit 0})]
      (with-out-str (doall (a/install! :osx/login-shell {} {fish {}} {}))))
    (is (= [["chsh" "-s" fish]] @calls))))

(defn- install-login-shell [exit]
  (with-redefs [a/exec! (fn [_ _] {:exit exit})]
    (let [results (atom nil)
          out (with-out-str (reset! results (doall (a/install! :osx/login-shell {} {fish {}} {}))))]
      {:out out :result (first @results)})))

(deftest login-shell-install-advice-test
  (testing "a changed login shell → syn advises logging out of macOS, since GUI apps inherit SHELL from the login session"
    (let [{:keys [out result]} (install-login-shell 0)]
      (is (= :ok (:status result)))
      (is (= 1 (count (:detail result))))
      (is (re-find #"(?i)log out" out))))

  (testing "a failed chsh → no advice"
    (let [{:keys [out result]} (install-login-shell 1)]
      (is (= :error (:status result)))
      (is (empty? (:detail result)))
      (is (not (re-find #"(?i)log out" out))))))

(defn- module [source step] {:step step :source source})

(deftest login-shell-at-most-one-test
  (testing "one login shell is planned"
    (is (= {fish {}}
           (:osx/login-shell (:merged (p/merge-layers [(module "cfg/fish" {:osx/login-shell {fish {}}})]))))))

  (testing "two login shells in one module are rejected"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"More than one :osx/login-shell"
          (p/merge-layers [(module "cfg/fish" {:osx/login-shell {fish {} "/bin/zsh" {}}})]))))

  (testing "two login shells across modules are rejected"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"More than one :osx/login-shell"
          (p/merge-layers [(module "cfg/fish" {:osx/login-shell {fish {}}})
                           (module "cfg/zsh" {:osx/login-shell {"/bin/zsh" {}}})])))))
