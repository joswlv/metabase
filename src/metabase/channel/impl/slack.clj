(ns metabase.channel.impl.slack
  (:require
   [clojure.string :as str]
   [metabase.channel.core :as channel]
   [metabase.channel.render.core :as channel.render]
   [metabase.channel.render.dashboard-pdf :as dashboard-pdf]
   [metabase.channel.settings :as channel.settings]
   [metabase.channel.shared :as channel.shared]
   [metabase.channel.slack :as slack]
   [metabase.channel.urls :as urls]
   [metabase.parameters.shared :as shared.params]
   [metabase.system.core :as system]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.markdown :as markdown]))

(set! *warn-on-reflection* true)

(defn- channel-name->id
  "Converts channel name (e.g., \"#test-channel\") to channel ID (e.g., \"C1234567890\")
   by looking up in the cached channels list."
  [channel-name]
  (when channel-name
    (let [;; Remove # prefix if present
          name-without-prefix (if (str/starts-with? channel-name "#")
                                (subs channel-name 1)
                                channel-name)
          channels (:channels (channel.settings/slack-cached-channels-and-usernames))
          matching-channel (first (filter #(and (= "channel" (:type %))
                                               (or (= name-without-prefix (:name %))
                                                   (= channel-name (:display-name %))))
                                         channels))]
      (when matching-channel
        (log/infof "🔍 Found channel ID for '%s': %s" channel-name (:id matching-channel))
        (:id matching-channel)))))

(defn- parse-channel-value
  "Parses channel value which can be:
   - JSON string with {:channel \"#name\", :channel_id \"C123\"} → returns \"C123\"
   - Plain channel ID string \"C1234567890\" → returns as-is
   - Legacy channel name \"#test-channel\" → looks up ID from cache"
  [value-str]
  (log/infof "🔍 parse-channel-value input: '%s'" value-str)
  (when value-str
    (let [result
          (try
            ;; Try to parse as JSON
            (let [parsed (json/decode+kw value-str)]
              (log/infof "🔍 Parsed JSON: %s" parsed)
              (if (map? parsed)
                ;; It's a JSON object, extract channel_id
                (let [channel-id (:channel_id parsed)]
                  (log/infof "🔍 Extracted channel_id: '%s'" channel-id)
                  channel-id)
                ;; JSON parsing returned non-map (shouldn't happen), use as-is
                (do
                  (log/infof "🔍 Not a map, using as-is: '%s'" value-str)
                  value-str)))
            (catch Exception e
              ;; Not JSON, check if it's a channel name or plain ID
              (log/infof "🔍 JSON parse failed, checking if channel name or plain ID: '%s'" value-str)
              (if (or (str/starts-with? value-str "#")
                     ;; If it doesn't start with C (channel ID pattern), treat as name
                     (not (str/starts-with? value-str "C")))
                ;; It's a channel name, try to look up ID
                (let [channel-id (channel-name->id value-str)]
                  (if channel-id
                    (do
                      (log/infof "🔍 Converted channel name to ID: '%s' → '%s'" value-str channel-id)
                      channel-id)
                    (do
                      (log/warnf "⚠️ Could not find channel ID for name: '%s'" value-str)
                      nil)))
                ;; It's already a plain channel ID
                (do
                  (log/infof "🔍 Using as plain channel ID: '%s'" value-str)
                  value-str))))]
      (log/infof "🔍 parse-channel-value output: '%s'" result)
      result)))

(defn- notification-recipient->channel
  "Extracts channel ID from notification recipient.
   Returns the channel ID for Slack API calls, or nil if no valid ID found."
  [notification-recipient]
  (log/infof "🔍 notification-recipient: %s" notification-recipient)
  (when (= (:type notification-recipient) :notification-recipient/raw-value)
    (let [raw-value (-> notification-recipient :details :value)]
      (log/infof "🔍 notification-recipient raw-value from DB: '%s'" raw-value)
      (let [channel-id (parse-channel-value raw-value)]
        (log/infof "🔍 notification-recipient parsed channel-id: '%s'" channel-id)
        (when-not channel-id
          (log/warnf "⚠️  No channel ID found for value: '%s' - Run migration script if needed!" raw-value))
        channel-id))))

(defn- escape-mkdwn
  "Escapes slack mkdwn special characters in the string, as specified here:
  https://api.slack.com/reference/surfaces/formatting."
  [s]
  (-> s
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")))

(defn- truncate
  "If a string is greater than Slack's length limit, truncates it to fit the limit and
  adds an ellipsis character to the end."
  [mrkdwn limit]
  (if (> (count mrkdwn) limit)
    (-> mrkdwn
        (subs 0 (dec limit))
        (str "…"))
    mrkdwn))

(def header-text-limit       "Header block character limit"  150)
(def block-text-length-limit "Section block character limit" 3000)
(def ^:private attachment-text-length-limit                  2000)

(defn- parameter-markdown
  [parameter]
  (truncate
   (format "*%s*\n%s" (:name parameter) (shared.params/value-string parameter (system/site-locale)))
   attachment-text-length-limit))

(defn- maybe-append-params-block
  "Appends an inline parameters block to a collection of blocks if parameters exist."
  [blocks inline-parameters]
  (if (seq inline-parameters)
    (conj blocks {:type "section"
                  :fields (mapv
                           (fn [parameter]
                             {:type "mrkdwn"
                              :text (parameter-markdown parameter)})
                           inline-parameters)})
    blocks))

(defn- text->markdown-section
  [text]
  (let [mrkdwn (markdown/process-markdown text :slack)]
    (when (not (str/blank? mrkdwn))
      {:type "section"
       :text {:type "mrkdwn"
              :text (truncate mrkdwn block-text-length-limit)}})))

(defn- mkdwn-link-text [url label]
  (if url
    (let [url-length       (count  url)
          const-length     3
          max-label-length (- block-text-length-limit url-length const-length)
          label' (escape-mkdwn label)]
      (if (< max-label-length 10)
        (truncate (str "(URL exceeds slack limits) " label') block-text-length-limit)
        (format "<%s|%s>" url (truncate label' max-label-length))))
    label))

(def ^:private slack-width
  "Maximum width of the rendered PNG of HTML to be sent to Slack. Content that exceeds this width (e.g. a table with
  many columns) is truncated."
  1200)

(defn- part->sections!
  "Converts a notification part directly into Slack Block Kit blocks."
  ([part]
   (part->sections! {} part))
  ([all-params part]
   (let [part (channel.shared/maybe-realize-data-rows part)]
     (case (:type part)
       :card
       (binding [urls/*dashcard-parameters* all-params]
         (let [{:keys [card dashcard result]}         part
               {card-id :id card-name :name :as card} card
               title                                  (or (-> dashcard :visualization_settings :card.title)
                                                          card-name)
               rendered-info                          (channel.render/render-pulse-card :inline (channel.render/defaulted-timezone card) card dashcard result)
               title-link                             (if dashcard
                                                        (urls/dashcard-url dashcard)
                                                        (when-not (= :table-editable (:display card))
                                                          (urls/card-url card-id)))]
           (conj (maybe-append-params-block
                  [{:type "section"
                    :text {:type     "mrkdwn"
                           :text     (mkdwn-link-text title-link title)
                           :verbatim true}}]
                  (-> dashcard  :visualization_settings :inline_parameters))
                 (if (:render/text rendered-info)
                   {:type "section"
                    :text {:type "plain_text"
                           :text (:render/text rendered-info)}}
                   {:type       "image"
                    :slack_file {:id (-> rendered-info
                                         (channel.render/png-from-render-info slack-width)
                                         (slack/upload-file! (format "%s.png" title))
                                         :id)}
                    :alt_text   title}))))

       :heading
       [(maybe-append-params-block (text->markdown-section (format "## %s" (:text part))) (:inline_parameters part))]

       :text
       [(maybe-append-params-block (text->markdown-section (:text part)) (:inline_parameters part))]

       :tab-title
       [(text->markdown-section (format "# %s" (:text part)))]))))

(def ^:private SlackMessage
  [:map {:closed true}
   [:channel :string]
   [:blocks  [:sequential :map]]])

(mu/defmethod channel/send! :channel/slack
  [_channel {:keys [channel blocks]} :- SlackMessage]
  (doseq [block-chunk (partition-all 50 blocks)]
    (slack/post-chat-message! {:channel channel :blocks block-chunk})))

;; ------------------------------------------------------------------------------------------------;;
;;                                      Notification Card                                          ;;
;; ------------------------------------------------------------------------------------------------;;

(mu/defmethod channel/render-notification [:channel/slack :notification/card] :- [:sequential SlackMessage]
  [_channel-type {:keys [payload]} {:keys [recipients]}]
  (let [blocks (concat [{:type "header"
                         :text {:type "plain_text"
                                :text (truncate (str "🔔 " (-> payload :card :name)) header-text-limit)
                                :emoji true}}]
                       (part->sections! (:card_part payload)))
        ;; Filter out nil values - keep only valid channel IDs
        channel-ids (keep notification-recipient->channel recipients)]
    (doall (for [channel-id channel-ids]
             {:channel channel-id
              :blocks  blocks}))))

;; ------------------------------------------------------------------------------------------------;;
;;                                    Dashboard Subscriptions                                      ;;
;; ------------------------------------------------------------------------------------------------;;

(mu/defmethod channel/render-notification [:channel/slack :notification/dashboard] :- [:sequential SlackMessage]
  [_channel-type {:keys [payload]} {:keys [recipients]}]
  (let [dashboard       (:dashboard payload)
        dashboard-parts (:dashboard_parts payload)
        dashboard-name  (:name dashboard)]
    (log/infof "🔍 Dashboard notification - recipients count: %d" (count recipients))
    (log/infof "🔍 Dashboard notification - recipients: %s" recipients)

    (let [;; Filter out nil values - extract channel IDs
          channel-ids (keep notification-recipient->channel recipients)]
      (log/infof "🔍 Dashboard notification - extracted channel IDs: %s" channel-ids)

      (if (empty? channel-ids)
        ;; No valid channel IDs - log error and return empty
        (do
          (log/error "❌ No valid Slack channel IDs found! Run migration script if you have old subscriptions.")
          [])

        ;; We have valid channel IDs - proceed with upload
        (let [channels-str (str/join "," channel-ids)]
          (log/infof "🔍 Dashboard notification - channel IDs for upload: '%s'" channels-str)
          (try
            ;; Generate PDF and upload directly to channels
            (log/infof "Generating PDF for dashboard: %s" dashboard-name)
            (let [pdf-bytes (dashboard-pdf/render-dashboard-to-pdf dashboard-parts)]
              ;; Upload and share to all channels with dashboard title
              (slack/upload-file! pdf-bytes
                                 (format "%s.pdf" dashboard-name)
                                 channels-str
                                 dashboard-name)
              (log/infof "✅ Uploaded and shared PDF to channels: %s" channels-str))

            ;; Return empty messages - file was already shared via completeUploadExternal
            []

            (catch Exception e
              (log/error e "Failed to upload dashboard PDF to Slack")
              ;; Fallback: send error message to each channel
              (doall
               (for [channel-id channel-ids]
                 {:channel channel-id
                  :blocks  [{:type "section"
                             :text {:type "mrkdwn"
                                    :text (format ":warning: Failed to send dashboard PDF: %s" (.getMessage e))}}]})))))))))
