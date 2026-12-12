# Library

- `LibraryStories` holds the repository's own list. Compare it by identity; never copy it.
- `LibraryScreenModel` follows the library and playback only while a renderer collects `state`. `onRender()` catches it up.
- Preference changes (tab, sort, layout, card dismissal) apply at once and save in the background. A failed save puts the saved value back.
- Only a `LibraryBuildKey` change rebuilds the screen. Everything else patches in place. Never rebind cards during a scroll gesture; a download tick rebinds nothing.
- Card holders build their views once and rebind values. Hide optional lines and badges (GONE); never remove them.
- Add every new field a card shows to `LibraryCardContent`, or `LibraryCardDiff` will not rebind on it.
- End a rebind with `remeasureLibraryCard`. `LibraryCoverSlot` clears the reused view's bounds before loading, because Coil sizes from the view and columns differ by a pixel.
- When changing card binding, compare recycled holders (scroll far, fling back) with fresh ones.
- Selection actions live in the model; the renderer keeps the confirm, the move sheet and the toasts.
- System Back closes selection first, then clears search and tags. Call `refreshBackCallback()` when `backClears` changes.
- Per-tab scroll offsets live in the model (`rememberScroll`), not in `RouteViewMemory`.
- New stories from Add story or the browser import in the background through `StoryImportControls.start` (`docs/sources/resumable-imports.md`). Never go back to a screen-scoped fetch for them. Local folder import is the exception: it reads files at once, so `LocalLibraryRenderer` keeps `syncStory`.
- `AuthorNovelsScreenModel` recomputes on each render; it does not follow the library live.
