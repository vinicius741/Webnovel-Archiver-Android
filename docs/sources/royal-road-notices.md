# Royal Road inserted notices

- Emptying the notice marker is safe. Across a library of about 14,000 stored chapters the marker held only notices or leftover punctuation, never story text, and Royal Road's own CSS hides it.
- To inspect live chapter markup, use a browser-rendered page. A plain HTTP request gets Cloudflare's challenge.
- Dash separators vary in length from chapter to chapter, and a sentence entry is an exact match. Point users at the "Remove separator lines" regex preset instead.
- After changing paragraph-class compaction, run `RoyalRoadParagraphClassesTest` with `WNA_RR_SAMPLES` set to a folder of chapters pulled from the device. It checks real chapters and prints the saving.
- The `InsertedNoticeMarkerMonitor` notification (50 Royal Road downloads in a row without a marker) means the markup changed. Update `RoyalRoadNoticeMarker`. Until then the sentence list alone cleans chapters and removes nothing by mistake.
