(ns metabase.app-db.custom-migrations.migrate-slack-channel-names-to-ids
  "Migration to convert Slack channel names to channel IDs in pulse_channel.details.

   Background:
   - Old format: {:channel \"#test-dataops-bot\"}
   - New format: {:channel \"C1234567890\"}

   This migration queries the Slack API to convert all channel names to IDs.

   IMPORTANT: This migration requires Slack to be configured with a valid token.
   Run this migration with: (require '[metabase.app-db.custom-migrations.migrate-slack-channel-names-to-ids :as m]) (m/migrate-all-slack-channels!)"
  (:require
   [clj-http.client :as http]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- channel-name?
  "Check if value looks like a channel name (starts with # or doesn't start with C)."
  [value]
  (and (string? value)
       (not (str/blank? value))
       (or (str/starts-with? (str/trim value) "#")
           (not (str/starts-with? (str/trim value) "C")))))

(defn- get-slack-token
  "Get Slack token from settings."
  []
  (or (t2/select-one-fn :value :model/Setting :key "slack-app-token")
      (t2/select-one-fn :value :model/Setting :key "slack-token")))

(defn- slack-api-call
  "Make a GET request to Slack API."
  [endpoint params]
  (let [token (get-slack-token)
        url (str "https://slack.com/api/" endpoint)
        query-params (assoc params :token token)]
    (with-open [reader (io/reader (:body (http/get url {:query-params query-params :as :stream})))]
      (json/decode+kw reader))))

(defn- convert-channel-name-to-id
  "Convert a single channel name to channel ID using Slack API."
  [channel-name]
  (try
    (let [trimmed (str/trim channel-name)
          name-without-hash (if (str/starts-with? trimmed "#")
                              (subs trimmed 1)
                              trimmed)]
      (log/infof "Converting channel name '%s' to ID..." trimmed)

      ;; Query Slack API with pagination
      (loop [cursor nil
             page-num 1]
        (let [params (cond-> {:exclude_archived true
                              :types "public_channel,private_channel"
                              :limit 1000}
                       cursor (assoc :cursor cursor))
              response (slack-api-call "conversations.list" params)
              channels (:channels response)]

          ;; Search current page
          (if-let [found-channel (some #(when (= (:name %) name-without-hash) %) channels)]
            (do
              (log/infof "✅ Converted '%s' → '%s'" trimmed (:id found-channel))
              (:id found-channel))

            ;; Check next page
            (if-let [next-cursor (not-empty (get-in response [:response_metadata :next_cursor]))]
              (do
                (log/debugf "Checking page %d..." (inc page-num))
                (recur next-cursor (inc page-num)))

              ;; Not found
              (do
                (log/warnf "❌ Channel '%s' not found in Slack workspace" trimmed)
                nil))))))
    (catch Exception e
      (log/errorf e "Failed to convert channel name '%s': %s" channel-name (.getMessage e))
      nil)))

(defn- migrate-pulse-channel!
  "Migrate a single pulse channel to JSON-encoded format.
   Old format: {:channel \"#test-dataops-bot\"}
   New format: {:channel \"{\\\"channel\\\":\\\"#test-dataops-bot\\\",\\\"channel_id\\\":\\\"C123\\\"}\"}"
  [{:keys [id details]}]
  (let [channel-value (get details :channel)]
    (cond
      ;; Already JSON format (starts with {), skip
      (and (string? channel-value) (str/starts-with? (str/trim channel-value) "{"))
      (do
        (log/debugf "Skipping pulse_channel %d: already in JSON format" id)
        {:success true :id id :skipped true})

      ;; Has channel name, convert to JSON format
      (channel-name? channel-value)
      (if-let [channel-id (convert-channel-name-to-id channel-value)]
        (let [json-value (json/encode {:channel channel-value :channel_id channel-id})]
          (t2/update! :model/PulseChannel id
                      {:details (assoc details :channel json-value)})
          (log/infof "✅ Migrated pulse_channel %d: '%s' → JSON with ID '%s'" id channel-value channel-id)
          {:success true :id id :channel channel-value :channel_id channel-id})
        (do
          (log/errorf "❌ Failed to migrate pulse_channel %d: channel '%s' not found" id channel-value)
          {:success false :id id :channel channel-value :error "channel_not_found"}))

      ;; Already a channel ID (from previous migration), need to look up name
      :else
      (do
        (log/warnf "pulse_channel %d has channel ID '%s' without name - keeping as-is" id channel-value)
        {:success true :id id :skipped true}))))

(defn migrate-all-slack-channels!
  "Main migration function: converts all Slack channel names to IDs.

   Returns a map with migration statistics:
   {:total N, :migrated N, :skipped N, :failed N, :failures [...]}"
  []
  (if-not (get-slack-token)
    (do
      (log/warn "Slack is not configured, skipping migration")
      {:total 0 :migrated 0 :skipped 0 :failed 0})

    (do
      (log/info "Starting Slack channel name → ID migration...")

      (let [slack-channels (t2/select :model/PulseChannel
                                      :channel_type "slack")
            total-count (count slack-channels)]

        (log/infof "Found %d Slack pulse channels to process" total-count)

        (if (zero? total-count)
          (do
            (log/info "No Slack channels found, nothing to migrate")
            {:total 0 :migrated 0 :skipped 0 :failed 0})

          (let [results (mapv migrate-pulse-channel! slack-channels)
                migrated (count (filter #(and (:success %) (not (:skipped %))) results))
                skipped (count (filter :skipped results))
                failed (count (filter #(not (:success %)) results))
                failures (filter #(not (:success %)) results)]

            (log/infof "Migration complete: %d total, %d migrated, %d skipped, %d failed"
                       total-count migrated skipped failed)

            (when (seq failures)
              (log/errorf "Failed migrations: %s" (pr-str failures)))

            {:total total-count
             :migrated migrated
             :skipped skipped
             :failed failed
             :failures failures}))))))

(defn rollback-slack-channels!
  "Rollback function: NOT IMPLEMENTED.

   Since we don't store the original channel names, rollback is not possible.
   You would need to restore from a database backup."
  []
  (throw (ex-info "Rollback not supported. Please restore from database backup." {})))
