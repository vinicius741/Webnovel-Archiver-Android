package com.vinicius741.webnovelarchiver.ai

/** Prompt presets work across providers, including models without a style parameter. */
enum class CoverStyle(
    val label: String,
    val direction: String,
) {
    PAINTERLY_ANIME(
        "Painterly anime",
        "Paint semi-realistic anime key art with expressive features, softly sculpted shading, luminous rim light and flowing contours. " +
            "Use a strong diagonal gesture and atmospheric depth, with the sharpest detail on the protagonist.",
    ),
    CINEMATIC_ANIME(
        "Cinematic anime",
        "Paint semi-realistic anime key art as cinematic concept art: a richly textured digital painting with dense, " +
            "visible brushwork, crisp clean linework and razor-sharp focus on the protagonist. Use high-contrast " +
            "cinematic lighting with a bright rim light, deep rich shadows and vivid, saturated jewel tones.",
    ),
    VEILED_LIGHT(
        "Veiled Light",
        "Paint an airy digital fantasy character study with the economy of a loose color sketch. A delicate, " +
            "slightly anime-stylized face with realistic proportions, softly shaded eyelids and translucent warm cheeks " +
            "is the one resolved area. Let cool lavender skylight fill even the deepest shadows. Group hair and " +
            "clothing into large, smooth, simple shapes. Let their edges disappear into light. Block the surroundings " +
            "in pale misty slabs with a few wide, visibly unfinished dry-brush marks. Break a diagonal patch of " +
            "overexposed sunlight across the figure. Only a few tiny, almost white dabs of reflected light on lashes, " +
            "wet lips and ornaments cut sharply through the haze. Keep colors muted and milky, eyes naturally " +
            "reflective.",
    ),
    GRITTY_ANIME(
        "Gritty anime",
        "Draw a gritty full-color light novel illustration from a slightly tilted low angle. Use angular anime features, " +
            "scratchy ink contours, dense crosshatching, deep black shadows and fine printed halftones. " +
            "Contrast amber rim light with muted violet-gray shadows, keeping the expression sharply defined.",
    ),
    PHOTO(
        "Photorealistic",
        "Create a photorealistic live-action film still with natural proportions, lifelike skin and fabric textures, " +
            "physically believable light and shadows, and a sharp subject against a softly focused background.",
    ),
    NOUVEAU(
        "Art Nouveau",
        "Design an Art Nouveau lithograph with graceful curved outlines, interlocking flat shapes, decorative rhythms and gold accents.",
    ),
    FREE("No preset", ""),
    ;

    private val instruction: String
        get() = "Cover style ($label). $direction Use this rendering style throughout, overriding conflicting medium instructions."

    /** Keep the exact art direction with paid drafts and history, separate from editable scene text. */
    fun applyTo(scene: String): String {
        val body = sceneText(scene)
        return if (this == FREE || body.isBlank()) body else "$instruction\n\n$body"
    }

    companion object {
        /** Retired presets whose paragraph may still open a saved prompt, with the preset that replaced them. */
        private val RETIRED =
            mapOf(
                "Cover style (Cel anime). Draw vibrant anime with crisp tapered outlines, bold flat colors, two-tone cel shadows " +
                    "and precise graphic highlights. Use this rendering style throughout, overriding conflicting medium instructions." to
                    CINEMATIC_ANIME,
                "Cover style (Manga). Draw a monochrome manga illustration in black ink on white, with varied line weights, " +
                    "deep spot blacks and delicate screentones. Use this rendering style throughout, " +
                    "overriding conflicting medium instructions." to
                    VEILED_LIGHT,
            )

        fun fromPrompt(prompt: String): CoverStyle? =
            entries.firstOrNull { it != FREE && prompt.startsWith(it.instruction + "\n\n") }
                ?: RETIRED.entries.firstOrNull { prompt.startsWith(it.key + "\n\n") }?.value

        fun sceneText(prompt: String): String = if (fromPrompt(prompt) == null) prompt else prompt.substringAfter("\n\n")
    }
}
