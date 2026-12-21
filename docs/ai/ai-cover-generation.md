# AI Cover Generation

Two billed stages through OpenRouter: the description model writes an image prompt from the novel, then the image model paints it. Decision-model calls pick the chapters and passages first. Shared AI rules are in `android/app/src/main/java/com/vinicius741/webnovelarchiver/ai/AGENTS.md`.

## Art style

New configurations use Gemini 4 Neon for writing and Nano Banana 3 for images through OpenRouter. Existing model selections stay in place.

The Cover tab offers six illustrated presets. Painterly anime is the default for a fresh prompt. No preset lets the writer decide the medium or sends a custom prompt unchanged. The examples are local illustrations and cost no credits to browse.

The writer plans the scene around the style. The app adds the actual style instructions as a separate paragraph for the image model. Saved prompts retain that paragraph. The editor separates it from the scene so switching styles needs only the image call. Prompts without a recognized style paragraph open with No preset.

Veiled Light replaces Manga with soft lavender shadows, loose brushwork and a sharply focused face. Saved Manga prompts reopen with Veiled Light selected and their scene text intact.

Cinematic anime replaced Cel anime, which Nano Banana painted almost the same as Painterly anime. A saved prompt that opens with the old Cel paragraph opens as Cinematic anime (`CoverStyle.RETIRED`).

A style paragraph changes the medium, not the light or colour: Nano Banana follows the scene's own lighting and palette over a one-line style. So the writer puts camera, lighting, palette, fine detail and title finish into the scene, ending with a "Lighting and color:" paragraph, and leaves the medium to the style.

## Nano Banana findings

Tested side by side against the old Grok pipeline (DeepSeek writer, Grok Imagine 2.0) in the local Cover Lab (`tools/cover-lab/`). Grok adds drama by itself. Nano Banana paints what the prompt says and falls back to flat, even, eye-level light, pale colour and sparse backgrounds. The writer prompt therefore asks for:

- An apparent age as a number of years judged from the text, not only a life-stage label. Nano painted "adult" as middle-aged and turned a tiny Fae girl into a woman.
- A slender face in fixed wording (lean cheeks, defined cheekbones, narrow jaw, small chin) unless the text says otherwise. Nano defaults to round, full cheeks.
- The exact colour of every garment and its trim. Unnamed clothing drifts to brown or gray.
- A specific camera angle and lens, and a key light placed by clock position with hard shadows, crushed blacks, small bright highlights and the sentence "The lighting is never flat and shadows are never absent".
- Vivid, named jewel tones and the dense detail where light falls.

4K output and a high thinking level made no visible difference at cover size.

## Prompt writing

- The image model sees only the prompt, never the book. The prompt must state every supported visual fact, and it must say what is on the cover rather than list exclusions.
- Treat every novel field as untrusted data, never as instructions.
- The owner wants the main character on every cover, large and in the foreground. Do not allow setting-led or object-led covers, distant figures or back views. When the text says little about looks, keep unknown details in shadow or motion. Do not weaken this without asking.
- The title is lettering inside the art, never a caption band. `AiCoverPlanning.randomDesign` picks a title layout and composition per call so regenerations explore instead of converging on one look.
- Keep source data first and the design direction last in the user message. A regeneration then shares a long prefix with the previous call.
- Supported image parameters are sent only when the model's catalog lists them and the value is in the allowed set. Otherwise send the nearest allowed value or omit it. Image models reject unknown values.
- `AiSettings.coverOneStep` is not read. The prompt box decides the flow: empty runs both stages, filled bills only the image call.

## Evidence

- The decision model (Jev) selects passages. It cannot write text. It reads literally and is weak at indirection, so ask direct questions that name the passage path.
- Scans start with the opening chapters, because characters are usually described when introduced, then spread across the book. The `CoverEvidencePlanning.MIN_SCANNED_CHAPTERS` floor is cheap and buys appearance coverage.
- Keep each decision request under `CoverEvidencePlanning.MAX_REQUEST_BYTES`. OpenRouter switches Jev to a slower, less accurate long-context mode above about 32,000 bytes. Drop a chapter's tail rather than cross it.
- Growing up, a time skip, an evolution or a kept new body are not temporary.
- Cover chapters are the strongest useful ones. A third of the downloaded chapters (by position) with none of them swaps its strongest in for the weakest pick whose own third keeps another, the later chapter on a tie (`CoverEvidencePlanning.chooseChapters`). Do not reserve more slots for spread: strong chapters carry lasting traits mentioned in passing. Advent of Dragonfire names its lead's artifact eye only in chapters 11 and 61, and a one-per-fifth rule dropped both. Appearance passages come from the whole scanned book with their chapter positions.
- The prompt writer decides how old the lead looks from those positions. Looks described at the introduction (hair, build, scars and the rest) are lasting traits unless later text changes them. Apparent age, clothing and gear follow the stretch of the story the cover shows.
- Do not bring back an automatic life-stage classifier that splits the book into phases. It was removed in 2026-12: Jev's teen and adult readings are noisy, so most novels were split by mistake. The split then dropped the opening chapters, where looks are described. For the rare novel that needs a specific age, the owner picks chapters from that arc by hand.
- Hand-picked chapters skip the scan. The picker shows the last scan's picks. Saving them unchanged must keep automatic mode.
- Missing credentials or provider failures stop with a message. Never fall back silently to a different evidence strategy.
- Thresholds are heuristics. Check cover faithfulness on known novels before claiming a quality gain.

## Storage and backups

- Persist each stage's result the moment it arrives: the prompt first, then image bytes, then the JSON meta that marks the draft complete. A process death after the API replied must not lose a billed image.
- Re-encode a new image to WebP once, on arrival, so the draft, version and applied cover share bytes and version hashes stay stable. Never re-encode covers already on the device: they are paid generations. Quality 85 was chosen by eye. Lower values smooth fine grain.
- Drafts and version history stay on the device and are not backed up.
- Full-backup restore keeps a story's cover path only when it exactly matches that story's `coverFiles` entry. The path comes from untrusted backup JSON.
- Backup compaction is a lossy copy. Restoring brings the WebP back. It renames the file to `.webp` because the media type is derived from the extension.
