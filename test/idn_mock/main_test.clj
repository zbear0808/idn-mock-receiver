(ns idn-mock.main-test
  "The command line: what it takes, and that it says what's wrong with the
   rest instead of starting."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.main :as main]))

(defn- parsed
  "args' options, or the message they're refused with."
  [& args]
  (with-redefs [main/fail! (fn [& msg] (throw (ex-info (str/join " " msg) {::refused true})))]
    (try (#'main/parse-args args)
         (catch clojure.lang.ExceptionInfo e
           (if (::refused (ex-data e)) (ex-message e) (throw e))))))

(deftest ports-test
  (testing "0 (a free one) to 65535"
    (is (= [0 7300 65535] (map #(:port (parsed "--port" %)) ["0" "7300" "65535"]))))
  (testing "anything else is refused, not a random port"
    (doseq [port ["abc" "-5" "65536" "7255.5" ""]]
      (is (= (str "--port takes 0 to 65535, not " port) (parsed "--port" port))))))

(deftest a-missing-value-test
  (doseq [option ["--host" "--port" "--name" "--services" "--buffer" "--units" "--unit" "--unit-options"
                  "--record" "--scene" "--addon"]]
    (testing option
      (is (= (str option " takes a value") (parsed option)) "at the end")
      (is (= (str option " takes a value") (parsed option "--headless")) "before another option"))))

(deftest options-that-take-no-value-test
  (is (= {:headless? true :scope? true :name "Bench"}
         (select-keys (parsed "--headless" "--name" "Bench" "--scope") [:headless? :scope? :name])))
  (is (= "Unknown option: --nope" (parsed "--nope"))))
