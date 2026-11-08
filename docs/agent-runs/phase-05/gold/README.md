# Gold-set review queue (researcher pairs)

`gold-review-labels.csv` has 220 rows. Each row is one pair of author mentions (side `a`
and side `b`) taken from the entity-resolution candidates. Decide whether the two mentions
refer to the same researcher, and write one label in the last column, `label`:

- `same`: both mentions are the same person.
- `different`: they are two different people.
- `unsure`: the information in the row and in the linked source records is not enough to
  decide.

Rules:

- One label per row, exactly one of `same`, `different`, `unsure` (lowercase). Leave no row
  empty when you are done.
- Do not edit, add, remove, or reorder any other column or row. The pair ID and the record
  IDs (`*_mention_id`, `*_work_id`, `*_source_record_id`) trace each row to its source records.
- A cell that starts with an apostrophe followed by `=`, `+`, `-`, or `@` was protected
  against spreadsheet formulas. The apostrophe is not part of the source text.
- Save as "CSV UTF-8 (comma delimited)" under the same file name.

The system decisions for these pairs (outcome, score, rules, reason codes) are kept in a
separate file, `gold-review-system-decisions.csv`. **Do not open it while labeling**, so the
labels stay independent of the system. Labels are used only for evaluation and never for
matching rules or thresholds.

Sample: seed 20261107, sampler `er-review-queue-v1`, entity-resolution run `run:v1:77a47b12c5f37af303cad656ae732db52d7ba736341aada3279e03d40617145a`, policy
`er-v1`.
