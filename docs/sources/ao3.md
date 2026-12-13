# Archive of Our Own

- Read the chapter index from `/works/<id>/navigate`, then the first chapter with `view_adult=true`.
  This skips work-page redirects and gives the full chapter list and dates without fetching the
  whole work.
- Never send `view_full_work`. AO3 treats even `view_full_work=false` as a request for the entire
  work.
- Single-chapter works still use the real chapter ID (`ao3_chapter_<chapter-id>`), so content and
  progress survive when the author adds chapters.
- Only public works are supported. Login-restricted, unrevealed or deleted works must fail, never
  import a login page or placeholder. There is no AO3 login or session-transfer flow.
- AO3 content ratings are not quality scores: they go in `sourceMetadata.contentRating`, never
  `NovelMetadata.score`.
- Test fixtures are synthetic. When the parser breaks, compare them with AO3's open-source templates:
  [work](https://github.com/otwcode/otwarchive/blob/master/app/views/works/show.html.erb),
  [chapter](https://github.com/otwcode/otwarchive/blob/master/app/views/chapters/_chapter.html.erb),
  [index](https://github.com/otwcode/otwarchive/blob/master/app/views/works/navigate.html.erb).
