(ns shells-test
  (:require [clojure.test :refer [deftest testing is]]
            [actions :as a]
            [actions.osx :as osx]
            [outcome :as o]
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
