# Chapters removed from the source

- A table of contents that did not load completely makes chapters look removed. They are flagged, not dropped, and the next complete sync clears the flags.
- When the safety net in `AppRepository.commitSyncedStory` puts a chapter back, a merge path has a bug. Fix the merge; do not lean on the net.
- Hide on the Details notice only dismisses it. Never add a delete or discard action for kept chapters: an earlier Discard button was read as dismissing the notice and cost the owner 88 downloaded chapters.
- Deleting the whole novel is the only way to lose kept chapters. Its confirmation must count them, because the local copy is the only one left.
