# Downloads

- Queue list order is download priority: the scheduler takes each site's pending jobs first in, first out. Reorder, "Download now" and "Move to bottom" only rewrite list order (`DownloadQueueOrderPlanning`); keep it that way.
- On the Downloads screen, every queue change is a `QueueControl` sent through `QueueScreenModel.run`. `QueueScreen.kt`, `QueueListAdapter` and `QueueMenus` never call `DownloadEngine` or the repository.
- Battery: progress notifications go through `NotificationThrottle`. Put what the user must see at once in its urgent key (`urgentKey()`).
