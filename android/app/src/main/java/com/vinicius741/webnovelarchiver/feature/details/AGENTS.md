# Story page

- Only the story page patches its own views. To show new state, publish it (`StoryOperations`, the repository) or add it to `StoryPageUiState`.
- Click handlers that act on the story read it fresh from `StoryPageScreenModel`. Download events patch the page without re-rendering it, so a story captured at render time goes stale.
- Sync, cleanup and EPUB work belongs in `operations/StoryWork.kt`. The actions in `feature/story/` keep only busy checks, confirms, toasts and navigation.
- Add a quick story edit as a `StoryEdit` plus its rule in `StoryEditPlanning`. Keep the rule in step with `StoryMutations`; `StoryEditPlanningTest` checks only the bookmark and the title.
- Trend charts: attach one per animation frame and never animate the draw-in. MPAndroidChart rasterizes in software, so animating every card drops frames.
- Fit trend Y axes to the data, not to the full metric domain.
- MPAndroidChart 4 uses Kotlin properties and `IAxisValueFormatter`; do not copy v3 Java-style examples.
