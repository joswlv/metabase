(ns metabase.channel.render.dashboard-pdf
  "Logic for rendering dashboard subscription as PDF for Slack delivery.

   Each dashboard card is rendered as a separate PDF page."
  (:require
   [metabase.channel.render.card :as render.card]
   [metabase.channel.render.core :as channel.render]
   [metabase.channel.shared :as channel.shared]
   [metabase.util.log :as log])
  (:import
   (java.awt.image BufferedImage)
   (java.io ByteArrayInputStream ByteArrayOutputStream)
   (javax.imageio ImageIO)
   (org.apache.pdfbox.pdmodel PDDocument PDPage PDPageContentStream)
   (org.apache.pdfbox.pdmodel.common PDRectangle)
   (org.apache.pdfbox.pdmodel.graphics.image PDImageXObject)))

(set! *warn-on-reflection* true)

;; PDF page dimensions (A4 size at 72 DPI)
(def ^:private page-width-points 595.0)   ; A4 width in points
(def ^:private page-height-points 842.0)  ; A4 height in points

;; Image dimensions
(def ^:private default-card-width 1200)   ; Width for rendering cards

;; Calculate scale factor from pixels to PDF points
(def ^:private pixels-to-points-scale
  "Scale factor to convert pixel dimensions to PDF points"
  (/ page-width-points default-card-width))

(defn- png-bytes->buffered-image
  "Convert PNG bytes to BufferedImage"
  ^BufferedImage [^bytes png-bytes]
  (with-open [is (ByteArrayInputStream. png-bytes)]
    (ImageIO/read is)))

(defn- render-card-part-to-png
  "Render a single dashboard card part to PNG bytes with specified width"
  ^bytes [part width]
  (try
    (let [part-with-data (channel.shared/maybe-realize-data-rows part)
          {:keys [card dashcard result]} part-with-data
          card           (or card (:card part-with-data))
          timezone       (channel.render/defaulted-timezone card)
          rendered-info  (render.card/render-pulse-card :inline timezone card dashcard result)]
      (if (:render/text rendered-info)
        ;; For text results, return nil for now
        (do
          (log/debug "Skipping text result for card")
          nil)
        (channel.render/png-from-render-info rendered-info width)))
    (catch Exception e
      (log/error e "Failed to render card to PNG" {:part-type (:type part)})
      nil)))

(defn- add-image-page-to-pdf!
  "Add a BufferedImage as a new page to the PDF document"
  [^PDDocument document ^BufferedImage image]
  (try
    (let [image-width      (.getWidth image)
          image-height     (.getHeight image)
          ;; Convert pixel dimensions to PDF points
          page-width       (* image-width pixels-to-points-scale)
          page-height      (* image-height pixels-to-points-scale)
          ;; Create page with calculated size
          page             (PDPage. (PDRectangle. (float page-width) (float page-height)))
          ;; Convert BufferedImage to PDF image
          output           (ByteArrayOutputStream.)
          _                (ImageIO/write image "PNG" output)
          png-bytes        (.toByteArray output)
          pdf-image        (PDImageXObject/createFromByteArray document png-bytes nil)]

      (.addPage document page)

      ;; Draw the image on the page
      (with-open [content-stream (PDPageContentStream. document page)]
        (.drawImage content-stream pdf-image 0.0 0.0 (float page-width) (float page-height))))

    (catch Exception e
      (log/error e "Failed to add image page to PDF")
      (throw e))))

(defn render-dashboard-to-pdf
  "Render dashboard subscription as PDF bytes.

   Each dashboard card is rendered as a separate PDF page.

   Parameters:
   - dashboard-parts: Sequence of dashboard parts (cards, text, headings)

   Returns: byte array containing the PDF document"
  ^bytes [dashboard-parts]
  (try
    (log/infof "Rendering dashboard with %d parts to PDF" (count dashboard-parts))

    (with-open [document (PDDocument.)]
      ;; Render each card as a separate page
      (doseq [part dashboard-parts]
        (when (= :card (:type part))
          (when-let [png-bytes (render-card-part-to-png part default-card-width)]
            (try
              (let [card-image (png-bytes->buffered-image png-bytes)]
                (log/debugf "Adding card as PDF page: %dx%d"
                           (.getWidth card-image)
                           (.getHeight card-image))
                (add-image-page-to-pdf! document card-image))
              (catch Exception e
                (log/error e "Failed to add card to PDF"))))))

      (let [page-count (.getNumberOfPages document)]
        (if (zero? page-count)
          ;; No cards rendered, create empty placeholder page
          (do
            (log/warn "No cards rendered, creating placeholder PDF")
            (.addPage document (PDPage.)))
          (log/infof "Created PDF with %d pages" page-count)))

      ;; Save to bytes
      (with-open [output (ByteArrayOutputStream.)]
        (.save document output)
        (.toByteArray output)))

    (catch Exception e
      (log/error e "Failed to render dashboard to PDF")
      (throw e))))
