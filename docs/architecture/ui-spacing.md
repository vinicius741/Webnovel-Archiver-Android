# UI spacing

## Gaps

- Pick the `Spacing` token by relationship: `Spacing.SM` from a label to its control, `Spacing.LG`
  between related controls or an input and its actions, `Spacing.XL` between independent groups.
  New code uses `Spacing`, not the older `Space` alias.
- A horizontal scroller inside the padded body stops short of the display edge. When content must
  reach the sides, pass `fullWidthBody = true` to `screen()` and inset the other children by
  `SCREEN_SIDE_PADDING_DP` yourself.

## Forms

- `addItem` replaces the control's outer layout params. Keep a control's own styling separate
  from its position in the form.
- Put controls that belong together in one row or column, add it as one item, and use
  `Spacing.LG` inside it. Never add manual spacers between items.
- In dialogs, wrap the form in `scroll` and keep the action buttons outside the scrolling part.
  Call `applyFormStyle()` after `dialog.show()`; Android's default panning can hide the buttons
  of a tall form behind the keyboard.

## Actions

- Do not set a top margin on a button to separate it from the content above; the DSL builders
  (`button`, `fullButton`, `row`/`flow` with a button) already add the gap. Use `topMarginDp` or a
  `spacer` only for a deliberately different gap.
- A raw `addView(makeButton(...))` gets no gap. Use it only for dialog footers or custom rows.

## Copy

- Keep the dialog title and short control labels. Do not repeat a control's meaning in a
  subtitle or helper text. Show invalid input inline. Explain only a choice or consequence the
  user would otherwise miss.

## Visual check

Spacing constants cannot reveal clipping. After a layout change, cold-start onto the screen with
`dev_start_screen`, wait for settled content, and check both emulator displays. Open the keyboard,
scroll to the last group, confirm dialog actions stay reachable, and fold and unfold with the form
open.
