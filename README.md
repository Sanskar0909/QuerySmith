# QuerySmith

A command-line tool that connects to a Postgres database with a read-only
login, finds the most expensive queries, works out why they are slow, suggests
a fix, and tests the fix. The report carries evidence instead of opinion: every
number is labelled **estimated** (from a pretend index, via HypoPG) or
**measured** (from a real index, on a throwaway copy).

It is not limited to indexes. It diagnoses any cause it can read from a plan
(out-of-date statistics, a sort too big for memory, a tiny query called far too
often) and proves index fixes first, because an index can be tried without
changing the application or the data.

## What a report entry will look like

Numbers invented to show the shape:

```
#1  SELECT * FROM orders WHERE customer_id = $1 ORDER BY created_at DESC LIMIT $2
    38% of all database time · 1.2M calls · 41 ms each on average

    What is happening
      Postgres reads all 2,000,000 orders, throws away 1,999,949, then sorts the 51 left.

    Suggestion
      CREATE INDEX ON orders (customer_id, created_at DESC);

    Evidence
      Estimated (pretend index, live database)   planner would use it · cost 41,668 -> 82
      Measured  (real index, on a copy, 10 runs) 41.3 ms -> 0.07 ms
      Price of the index                         60 MB · every insert into orders gets slower
      Other top queries                          4 unchanged, 0 worse

    Rejected
      CREATE INDEX ON orders (status)            planner did not use it
```

## Status

| Milestone | | |
|---|---|---|
| M0 | Lab: a Postgres with planted slow queries | done |
| M1 | Every step done by hand, no code | done |
| M2 | `querysmith top`: collect and rank | done |
| M3 | `querysmith explain`: a real, timed plan, safely | done |
| M4 | Read the plan | done |
| M5 | Test an index, estimated | done |
| M6 | LLM explains and suggests | next |
| M7 | Test an index, measured | |
| M8 | Ship | |

## Try the lab

Needs Docker.

```bash
docker compose up -d --build --wait
docker compose exec db psql -U postgres -d shop -f /lab/seed.sql
lab/workload/run.sh
lab/psql.sh querysmith_ro
```

Then follow `lab/TOUR.md`.

## Run `querysmith top`

Needs Java 25 or newer. Maven comes through its wrapper, and the tests need
Docker.

```bash
./mvnw -q clean package            # build, and run the tests
export QUERYSMITH_DB='jdbc:postgresql://localhost:5433/shop?user=querysmith_ro&password=querysmith_ro'
./querysmith top                   # the ten queries with the most time in total
./querysmith top --user shop_app --top 5
./querysmith top --help
```

From the lab after one minute of traffic:

```
Connected as querysmith_ro to shop (PostgreSQL 18.6)

Queries by total time, worst first. Share is out of all the time recorded in this
database since pg_stat_statements was last reset.

 #  share     total   calls  per call  login     query
 1  39.3%    92.3 s     480  192.3 ms  shop_app  SELECT product_id, quantity, unit_price_cents FROM order_items WHERE order_id...
 2  20.2%    47.3 s     710   66.7 ms  shop_app  SELECT id, status, total_cents, created_at FROM orders WHERE customer_id = $1...
 3  14.2%    33.4 s      53  630.1 ms  shop_app  SELECT c.email, count(*) AS closed_tickets FROM support_tickets AS t JOIN cus...
 ...
10   0.1%  278.2 ms  73,480  0.004 ms  shop_app  SELECT name, price_cents FROM products WHERE id = $1  [possible N+1]
```

The third query is three times slower per run than the first, but runs about
a ninth as often, so it ranks lower. The tenth costs almost nothing per run and
is flagged anyway: called 73,480 times in a minute, it is most likely one
query per row of another query's result.

Connected with a login that can change data, the tool refuses to run, names
the tables that login could change, and prints the SQL for a read-only login.

## Run `querysmith explain`

`explain <n>` times query n of that list with `EXPLAIN ANALYZE`.
`pg_stat_statements` keeps each query with its values taken out (`$1`, `$2`),
so the tool first puts real ones back: the commonest value of the column a
`$1` is compared with, which is the slow case, and a typical one. Needs
PostgreSQL 16 or later.

```bash
./querysmith explain 3 --user shop_app
./querysmith explain 3 --user shop_app --timeout 2   # each run may take 2 s instead of 5
```

The measured report reads the PostgreSQL JSON plan into a tree, pulls out
findings (bad row estimates, disk-spilling sorts, scans discarding most rows,
and repeated steps whose per-loop time rounded to `0.000 ms`), and prints a
compact indented plan with each step's own time:

```
#2  shop_app · 19.1% of all database time · 192 calls · 58.7 ms each on average

    SELECT id, status, total_cents, created_at
    FROM orders
    WHERE customer_id = $1
    ORDER BY created_at DESC
    LIMIT $2

Values for each $
  $1  orders.customer_id  1      commonest
                          16540  typical
  $2  LIMIT               20     rows per call: 3,689 rows over 192 calls

Measured with $1 = 1, $2 = 20
  Findings
    - Seq Scan on orders discarded 1,956,895 of 2,000,300 rows read (98%).

  Plan (Execution Time: 73.4 ms)
    Limit                      own 0.0 ms   total 73.4 ms  rows 20
      -> Sort                  own 5.1 ms   total 73.4 ms  rows 20
        -> Seq Scan on orders  own 68.3 ms  total 68.3 ms  rows 43,405  [discarded 1,956,895]

Measured with $1 = 16540, $2 = 20
  Findings
    - Seq Scan on orders discarded 2,000,279 of 2,000,300 rows read (100%).

  Plan (Execution Time: 41.8 ms)
    Limit                      own 0.0 ms   total 41.8 ms  rows 20
      -> Sort                  own 0.0 ms   total 41.8 ms  rows 20
        -> Seq Scan on orders  own 41.8 ms  total 41.8 ms  rows 21  [discarded 2,000,279]
```

When a table's statistics are out of date (such as `support_tickets`), values
come from a sample of its rows and the report flags both the stale statistics
and any steps whose row estimates were off by 10x or more.

Every run is made safe:
- only a statement starting with `SELECT`, `WITH` or `VALUES` is tried;
- it runs inside a read-only transaction, which refuses a change however it
  is written;
- it is stopped after 5 s (`--timeout`), and gives up after 1 s waiting for
  another session's lock;
- a query whose runs already average over the limit is not started.

A `$` is filled only where the plan compares it with `=` to a table's column
(not `lower(email) = $1`, not `OFFSET $2`); a value is never made up. When a
`$` cannot be filled, or nothing could be run, the report shows the plan
without values instead, labelled estimated.

## Run `querysmith try`

`try "<CREATE INDEX ...>"` creates a pretend index in connection memory via
HypoPG (no disk writes, read-only login), re-plans the top queries before and
after with plain `EXPLAIN (FORMAT JSON)`, and reports estimated cost changes,
regressions, and estimated index size:

```bash
./querysmith try "CREATE INDEX ON orders (customer_id, created_at DESC)" --user shop_app
./querysmith try "CREATE INDEX ON customers (lower(email))" --user shop_app
./querysmith try "CREATE INDEX ON orders (status)" --user shop_app
```

Every number is labelled **Estimated** (pretend indexes cannot be timed with
`EXPLAIN ANALYZE`). Only a single `CREATE [UNIQUE] INDEX` statement is allowed,
and `hypopg_reset()` always runs in `finally` so no pretend index leaks.

## Docs

| File | What it covers |
|---|---|
| `docs/DESIGN.md` | the product, the milestones, every decision and its reason |
| `docs/LAB.md` | what is in the lab, how it is set up and why, what would break it |
| `lab/TOUR.md` | a one-hour walk-through of the lab, by hand |
| `lab/ANSWERS.md` | what is wrong with each planted query; the tool is marked against it |

## Stack

PostgreSQL 18 with `pg_stat_statements` and HypoPG. The tool: Java 25, pgjdbc
and picocli, built with Maven through its wrapper. Tests: JUnit 6, against a
real Postgres started by Testcontainers. Jackson reads plans as JSON.
