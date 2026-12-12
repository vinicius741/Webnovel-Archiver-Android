# Trending

- Ranking rules live only in `domain/metrics/TrendingPlanning.kt`. When you change them, update `docs/architecture/trending.md` and the "How Trending works" sheet in `TrendingViews.kt` in the same change.
- Rows only read their entry and open the novel. They never call the repository.
- The screen saves nothing. Rotation comes from the decay in the ranking, so do not add saved exposure or "seen" history.
