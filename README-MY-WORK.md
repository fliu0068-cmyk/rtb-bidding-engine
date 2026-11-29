# My changes on top of upstream

This repository is a **fork of [Dzq-corder/rtb-bidding-engine](https://github.com/Dzq-corder/rtb-bidding-engine)** (MIT License).
The original project is the work of its author; this fork keeps the upstream history and adds my reproduction/incremental work.
See `LICENSE` and `NOTICE` for the original copyright and license.

## What I added

### M2 (minimal): in-memory inverted index + BitSet candidate retrieval

Upstream describes M2 as “move the multi-dimension intersection from DB JOIN to in-memory BitSet”, but only as a plan/comment — there is no implementation in the upstream code.

This fork adds a **minimal, runnable version**:

- `src/main/java/com/rtb/service/CandidateIndexService.java`
  - builds `dimType -> dimValue -> BitSet(ad position)` from `ad`/`ad_target`;
  - `findCandidates(region, ageBucket, gender, categoryCode)`: three BitSets AND → candidate ads → category filter → sort by `bid` desc;
  - lazy load from DB on first use; in-memory `rebuild(...)` for tests.
- `src/main/java/com/rtb/dto/TargetRow.java` — one `ad_target` row for the index.
- `src/test/java/com/rtb/CandidateIndexServiceTest.java`
  - 5 ads / 9 target rows; verifies 3-dim intersection, 2-dim intersection, no-match, category filter.
- `BidService`: adds an optional `bitset` mode; **default is still `sql`** (M1 baseline), so existing behavior is unchanged.
- `application.yml`: `rtb.retrieval.mode: sql | bitset`.

## How to verify

```bash
# use JDK 17 (project targets Java 17)
JAVA_HOME=<path-to-jdk17> mvn -Dtest=CandidateIndexServiceTest test

# switch retrieval mode (default sql)
# application.yml: rtb.retrieval.mode: bitset
```

## Scope / limitations (honest)

- Minimal implementation for demo scale (hundreds to thousands of ads), **not** production 500k ads / 5M targeting rows.
- No incremental index update, no sharding, no off-heap storage.
- The M8 plan (bid_log indexes/partition) is **not** implemented.
- This is a reproduction + incremental work, not original authorship of the upstream system.

## My notes

`my-notes/` contains my reproduction summary, study notes and Q&A records (my own questions and
the discussion answers). It is isolated from the upstream code.
