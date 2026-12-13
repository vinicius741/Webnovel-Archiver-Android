# Local Folder

The Local source follows Mihon's local source: one picked folder, one subfolder (or top-level book
file) per novel, and Mihon's `details.json` keys and status numbers. Keep it compatible with Mihon
folders.

## Invariants

- Story and chapter IDs come from paths relative to the picked folder and from chapter titles, never
  from device URIs or chapter positions. Picking the folder again (new phone, restored backup) must
  keep every ID, and a chapter added mid-file must not change later IDs.
- A scan must never make a sync mark chapters removed because of a read error. Skip one unreadable
  book when others read; fail the whole scan when the folder or a page's text recognition fails.
- Recognized PDF text is kept as first saved and never redone (no re-recognize action, no redo after
  a layout fix or ML Kit update): new text would change chapter IDs.
- The folder grant and tree URI are per device. Keep them out of library JSON and backups.
- ML Kit's recognizer is bundled, so OCR works offline and without Play services. The release build
  needs the ML Kit keep rule in `android/app/proguard-rules.pro`.

## Pictures

- Chapters carry their pictures inside their HTML as `data:` URLs, so the reader, backups and EPUB
  export need no separate image files. The reader sanitizer allows base64 raster image `data:` URLs
  only on `<img src>` (blocking SVG and HTML payloads).
- EPUB: `<img>` and SVG-wrapped `<image>` sources are read from the book and inlined; a missing,
  remote or over-4 MB picture is dropped.
- PDF: every page after the first is rendered small (300 px wide) and searched for pictures
  (`PdfPictures`). The page's text lines are blanked out first: OCR line boxes on scanned pages
  (saved beside the text as `<page>.boxes`), else the text layer's bounds, else none. Ink left over
  forms blocks; a block that is big and solid enough, and holds a band of ink taller than a line of
  text, is a picture. Blank rows in the original page separate stacked pictures. When line positions
  match the text, the reader places the crops around the intervening words. Otherwise it keeps the
  words and puts the pictures after the page's text. Each marker becomes a JPEG crop when the chapter
  is downloaded. OCR skips words inside pictures. On reimport, the app checks older OCR results for
  missing lines on pages with multiple pictures and recognizes those pages again if needed.

## Known limits (accepted)

- Pictures arrive only in chapters downloaded since picture support; earlier chapters keep their
  text without them.

- Sync adds new chapters only. An edited file keeps old text; a renamed file reads as new chapters
  and the old ones become removed-from-source chapters.
- IDs come from entry names only: renaming a subfolder makes a new novel, and two folders with the
  same name are one story.
- TXT decoding covers BOM, UTF-8 and Windows-1252 only (no GBK or Shift-JIS).
- OCR is Latin-script only and keeps the usual OCR mistakes. Recognized text is not in backups, so a
  new phone recognizes the book again and an ID can change if a heading reads differently.
- Saved OCR text and local covers are not deleted with their novel.
- ML Kit sends Google anonymous usage statistics, never page images or text.

## Emulator QA

- Push sample books to `/sdcard/Documents/Novels` and cold-start with `dev_start_screen local`.
- The system folder picker ignores instant synthetic taps. Open folders with a short
  `longpress <x> <y> 150`, then press "Use this folder".
- For a scanned PDF, join rendered page images into a PDF with no text layer. Delete
  `files/local_source_ocr` with `run-as` to force recognition again.
