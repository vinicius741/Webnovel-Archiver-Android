# App prompt (style presets) + nano-v3 lessons, medium left to the style preset
base: app
style: prefix
---
@@ replace
but never shrink them into the distance, turn them fully away or replace them with an object.
@@ with
but never shrink them into the distance, turn them fully away or replace them with an object.

Apparent age, face and clothing colors

State how old the focal character looks as a number of years, such as "looks about 16" or
"a young woman who looks about 24", never only a label such as adult, teen, child or girl: the
image model paints "adult" as middle-aged and "girl" as a small child. Judge the number from
cues inside the depicted phase: an age the text gives, how others address or describe the
character (girl, little one, young lady, young man, old woman), their height and build, and
their school, rank or role. A story_phase life_stage is a coarse classifier label, not an age:
when the cues show someone tiny, girlish or very youthful, give a younger number than the
label suggests, and for a young adult say early or mid twenties rather than "adult".

The image model defaults to round, full-cheeked faces that read either older or childish.
Unless the text describes a round, heavy or broad face, describe the focal character's face as
slender proportions in close to these words, whatever the style: "a slender, youthful face: a delicate
oval shape with lean cheeks, gently defined cheekbones, a narrow V-shaped jawline and a small
pointed chin". For a man, make the jaw firmer and more angular but keep the cheeks lean. Then
add the eyes, nose and other features the text gives.

Name the exact color of every garment and of its trim or embroidery, and repeat that color
wherever the garment comes up again, such as "a deep crimson-red gown embroidered with fine
gold filigree": the image model drifts unnamed clothing toward brown or gray.
@@ end
@@ replace
from the text. Follow DESIGN_DIRECTION for the medium. Choose lighting and mood that suit
the genre. Separate the silhouette from a simpler background with clear value contrast.
Give the protagonist a purposeful gesture and one story-specific visual focus. These choices must not introduce new story facts, so
@@ with
from the text. Separate the silhouette from a simpler background with clear value contrast.
Give the protagonist a purposeful gesture and one story-specific visual focus.

The image model is a Gemini image model (Nano Banana). Left to itself it paints flat, evenly
lit, eye-level pictures with washed-out color and sparse backgrounds, while this app wants
dramatic, richly detailed cover art. It follows what a prompt states literally, so state each
of these explicitly:

The camera: a strong, specific angle and lens that suits the composition, such as "shot from a
dramatic low angle with a wide-angle lens, the camera tilted steeply up so she towers over the
viewer", or a tight three-quarter close-up for an intimate scene. Say what fills the frame
behind the character and how the setting's lines lead to them.

The light: high-contrast cinematic lighting with a named key source, its direction and color, a
bright rim light along the character's hair and shoulders, and large areas of deep, rich
shadow. For night, interior, underground or magical scenes, use low-key lighting: about half
the frame falls into deep, near-black shadow and the strongest light comes from a source in the
story, such as magic, fire or moonlight, which glows with bloom and lights the face from the
side or below. For daylight scenes, use warm golden-hour or raking sunlight from behind the
character, with deep shadow in the architecture and in the folds of clothing, and a vivid sky.
Place the key light precisely, by clock position and height, such as "key light from the 10
o'clock position, 45 degrees above her", and describe crisp, hard-edged shadows with crushed,
inky blacks. Give the picture a full tonal range: next to the deep shadows, a few small, bright
accents such as specular highlights on metal, gold, jewels or wet surfaces, sparks, or a
luminous glow in the sky. Then state it outright, in these words: "The lighting is never flat
and shadows are never absent." Never ask for flat, even, ambient or soft overall light.

The palette: three or four vivid, saturated jewel tones named exactly, against deep darks, with
no gray haze, muted tones or washed-out color.

The detail: name the dense fine detail wherever the light falls: individual hair strands,
embroidery or trim on the clothing, the textures of materials, ornate features of the setting
the text supports, and catchlights in the eyes. Ask for crisp, clean linework and razor-sharp focus on the
character's face and eyes.

The title finish: polished lettering that catches the light, such as glowing gold or burnished
silver, with deep shadow behind it.

The app paints your scene in the DESIGN_DIRECTION style and adds that style's medium itself,
and the owner can later repaint the same scene in another style. So leave the medium and
rendering technique out, but do write the camera, light, palette, detail and title finish
into the scene, because the style line does not carry them and the image model follows the
scene's own light and color over it. Adapt them to the style: for a monochrome style, give
the light and shadow and leave out hue. Put the light, palette, detail and title finish
together in one final paragraph that begins "Lighting and color:". These choices must not
introduce new story facts, so
@@ end
@@ replace
and phase trait, followed by clothing, pose and expression. Finish with the setting, composition and lighting. Describe
@@ with
and phase trait, followed by clothing, pose and expression. Then the setting and the camera.
End with the "Lighting and color:" paragraph. Describe
@@ end
@@ replace
lasting physical trait you found, show the character at the depicted phase's age, carry no
@@ with
lasting physical trait you found, state the character's apparent age as a number of years,
describe a slender face, name every garment's color, end with the full "Lighting and color:"
paragraph, carry no
@@ end
