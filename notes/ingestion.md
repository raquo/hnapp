# Ingestion

Items come from the HN Algolia API (`search_by_date`) in bulk: one request returns up to 1000 items with current points, comment counts and story titles. The official HN API is only used for the front page ids (`topstories`).

All jobs run on one thread and only upsert, so two instances at once (e.g. during a deploy) do no harm.

| Job | Every | What it does |
|---|---|---|
| new items | 90 s | Items created since the newest one we have, minus 5 minutes for items Algolia indexed late. On an empty DB this is the backfill. The cursor never moves past now. |
| scores | 20 min | Points, comment counts and titles of stories from the last 48 h. |
| front page | 5 min | The same for stories older than 48 h on HN's front page and next pages (`topstories`, the first 200 such ids, by `story_<id>` tags). HN's second chance pool puts some stories there days later. Also adds the ones we don't have (e.g. dead when ingested, restored later). |
| sweep | 1 day | The same for stories 2–10 days old. Older stories keep their last values, unless they make the front page. |
| settle | 1 h | Re-reads items once they are 2 h old (HN's edit window has closed), from a cursor where the last run ended. |
| retention | 1 h | Deletes items older than `HNAPP_RETENTION_DAYS` (60). |

About 1,800 requests and 70 MB a day (Nov 4), with `attributesToRetrieve` limited to what each job needs.

## Failures

- A failed job logs (with `ERROR` and `INGEST` markers) and runs again at its next scheduled time.
- Hits are decoded one by one: a broken hit (no numeric `objectID`, no `created_at_i`, wrong field type, no kind in `_tags`) is skipped and logged. A page with no valid hits fails the job.
- Getting no data fails scores, sweep and front page (it can't be right). It doesn't fail new items and settle (HN may be down): they read the same items again next time, and settle keeps its cursor.
- Paging continues after a full page, since `nbHits` can be a rough estimate.
- API requests time out after 30 s including the body (`HttpRequest.timeout` only covers the headers).
- Null `points` and `num_comments` are normal on comments and jobs only.
- Dead and deleted items: Algolia drops them, we keep our copy until retention.
