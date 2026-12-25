# Keeping the guide easy to enter

Follow [kuilt's voice](voice.md): a concrete story, compact prose, a little wit.
These checks catch density; the voice guide sets the editorial target.

Vale gates the README, all `Writerside/topics/*.md` and every module's
`module.md` (the API reference's module pages) in the required
`doc-citations` CI job, including docs-only changes.

## Limits

| Level | Pages | Maximum grade | Words per sentence |
| --- | --- | ---: | ---: |
| Entry | Overview, Warp, Heddle | 7 | 25 |
| Practical | Install, getting started, quick start, connections, fabrics, shared data, consensus, recognising devices, who is nearby, observability, testing | 11 | 40 |
| Technical | Other guide topics, new topics by default, README body, module pages | 13 | 60 |

README and practical-guide **opening body paragraphs** also have grade-7 and
25-word limits. This covers paragraphs before the first subheading, excluding
lists, tables, and callouts. Entry pages flag a short list of specialist terms.

Edit tiers in [`.vale.ini`](../.vale.ini) and rules in
[`.vale/styles`](../.vale/styles). Add new entry pages to the Entry section.
Design archives, internal plans, and the API docs generated from KDoc are
outside this gate; the module pages beside them are inside it.

The grade limits leave room for natural rhythm and compact prose. Sentence
limits and the entry jargon checks still apply.

## Reading the scores

**Flesch–Kincaid grade** estimates difficulty from sentence length and syllables.
Lower is easier. The report also shows **Flesch reading ease**: higher is easier.
Only grade is gated. Neither score measures accuracy or explains jargon.

Whole-page grades exclude code, headings, and table cells. Link labels count;
link targets and Writerside source-inclusion directives do not. Sentence checks
can still flag long sentences in lists or tables. Keep API names exact; never
hide ordinary prose in backticks or tables to improve a score.

Readability is a lexical property, not something Kotlin's type system can
check. Vale supplies the markup parser; the positive controls in
[`test-vale.py`](../.github/scripts/test-vale.py) prove the gates reject dense
prose, distinguish tiers, and skip code.

## Local checks

Install **Vale 3.22.0** on your PATH. CI pins and checksum-verifies that release.
No style download or `vale sync` is needed. From the repository root:

```sh
vale --no-global README.md Writerside/topics */module.md
python3 .github/scripts/test-vale.py
python3 .github/scripts/readability.py
```

These run the gate, its regression tests, and the metrics report respectively.
CI puts the report in its job summary. `--no-global` excludes personal settings.

## Starting point

Measured with Vale 3.22.0 on revision `034c7075`, before this pass. These are
whole-page scores, so the README row includes setup and reference material.

| Page | Before: reading grade | Before: reading ease | After this pass: reading grade |
| --- | ---: | ---: | ---: |
| Guide overview | 8.77 | 58.83 | 4.34 |
| Warp | 8.90 | 60.14 | 3.95 |
| Heddle | 9.74 | 61.03 | 4.83 |
| README | 10.07 | 48.99 | 9.70 |

The lower entry scores come partly from moving detail into companion pages.
Those pages keep short examples and explain the limits in more depth.
For current numbers across the whole guide, run the report above.
