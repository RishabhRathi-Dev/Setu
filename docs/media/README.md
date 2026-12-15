# Visual tour and repository media

Start with the pictures, then follow the linked guides for the exact contracts. These assets are checked in so GitHub can display them without an external image host.

## Architecture and offsets

![One Setu broker connects Java clients through TCP and request dispatch to partitioned FILE or IN_MEMORY logs](architecture.svg)

Transport owns sockets and frame admission; the broker owns topics and consumer progress; storage owns partition logs. FILE durability in the illustration refers to the default `DURABLE` acknowledgement. Embedded security authenticates and checks policy before dispatch. See the [architecture guide](../architecture.md) for Mermaid module, request, durability and lifecycle diagrams.

![Processing offsets zero and one in one partition means acknowledging next offset two; another partition has its own independent offsets](partition-offsets.svg)

The numbers above are a conceptual example. Ordering and offsets are per partition. In memory mode, join before producing records a member needs. See [messaging and storage](../../README.md#messaging-and-storage).

## Recorded demo

![Recorded output excerpt with expected lost-reply EOFException, successful identified retry, checkpoint recovery and DEMO PASSED](recovery-demo.png)

This is a typeset excerpt from the real [failure and recovery demo](../../examples/recovery-demo/README.md), not a live terminal screenshot. Only the expected exception message and final assertions are shown; the timestamped error header, stack frames and machine-specific evidence path are omitted. The text is wrapped for readability without changing the retained messages:

```text
java.io.EOFException: Broker closed the connection before replying
PASS: successful transaction reply lost; retry returned offset 0 without another append.
PASS: forcibly terminated broker recovered checkpoint; output count=1, committed input offset=1.
DEMO PASSED (single-node broker transaction; external effects are a separate boundary)
```

| Capture field | Value |
| --- | --- |
| Date | 2026-12-15 |
| Source revision | `ef5eb026cf7813a3ef6bc94b797d0977e6e861f1` |
| Working tree at run | Clean; before these media edits |
| Toolchain | Temurin 26.0.2.1+1; Python 3.14.3 |
| Host | Windows 11 |
| Command | `python examples/recovery-demo/run.py` |
| Result | Fresh server package build and demo exited successfully |
| Scope | One functional run; unenforced resources; no performance qualification |

The run retained its raw evidence locally under `examples/target/recovery-demo-jbqpmit3/`. That directory is ignored and is not required to view these assets. New runs create their own directory containing `result.txt`, `environment.json`, logs, metrics and broker data. Keep raw evidence local and preserve it when refreshing the media.

The animated version uses five illustrated scenes based on that verified sequence. It loops continuously, with each cycle lasting 20.5 seconds; timing does not represent broker latency. The source frames are [fetch](recovery-steps/01.svg), [commit and lost reply](recovery-steps/02.svg), [identified retry](recovery-steps/03.svg), [checkpoint and restart](recovery-steps/04.svg), and [recovered result](recovery-steps/05.svg).

<details>
<summary>Play the illustrated recovery walkthrough</summary>

![Five-step recovery walkthrough: fetch, commit and lose reply, retry, restart, verify one output and input next offset one](recovery-demo.gif)

</details>

The animation illustrates this specific FILE transaction. Ordinary produce retries can duplicate records. The transaction couples one input progress advancement to one output partition; database and HTTP effects have a separate boundary. The demo guide also includes an editable [Mermaid recovery sequence](../../examples/recovery-demo/README.md#recorded-run).

## GitHub social preview

![Setu social artwork with cyan and amber message tiles forming partition lanes on a navy background](social-preview.png)

[social-preview.png](social-preview.png) is 1280 × 640 and under 1 MB, ready for GitHub's repository **Settings → Social preview → Edit → Upload an image**. Adding it to the README does not set the repository's social preview; that upload is a separate repository setting. See [GitHub's social preview instructions](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/customizing-your-repository/customizing-your-repositorys-social-media-preview).

This is conceptual artwork made with the built-in image-generation tool. The [final prompt and generation details](social-preview-prompt.md) are retained with it. It contains no measured results.

## Editing and exporting

| Asset | Editable source | Use |
| --- | --- | --- |
| Architecture | [architecture.svg](architecture.svg) | README and architecture guide |
| Partition offsets | [partition-offsets.svg](partition-offsets.svg) | Messaging and consumer explanation |
| Recorded output card | [recovery-demo.svg](recovery-demo.svg) | Static PNG and accessible text above |
| Recovery GIF | Five SVG frames linked above | README and demo guide; static alternatives available |
| Social preview | [Generation prompt](social-preview-prompt.md) | Repository share card and README banner |

SVGs are self-contained: no remote fonts, scripts or linked images. Edit their text and shapes directly, retaining `<title>`, `<desc>` and descriptive Markdown alt text. They use Segoe UI with Arial/sans-serif fallbacks; installed fonts can change line widths. Check the rendered result for clipping, including at a README-sized width. Keep generated media out of benchmark publication markers.

To refresh the demo, set `JAVA_HOME` and `PATH` to JDK 26, run the command in the capture table, and verify both PASS assertions and `DEMO PASSED` in the new `result.txt`. Update the output card, walkthrough and provenance together if behavior changes. Do not substitute fabricated output or interpret the run as a capacity benchmark.

The optional [export helper](render.cjs) rasterizes the recorded-output SVG and joins the five storyboard frames into a GIF. It requires Node.js and Sharp 0.35.5 only when authoring media; neither is a broker/build/CI dependency. From the repository root, install the renderer in ignored build output and export:

```text
npm install --prefix target/media-tools --no-save --package-lock=false sharp@0.35.5
node docs/media/render.cjs ./target/media-tools/node_modules/sharp
python scripts/check-docs.py
git diff --check
```

The helper overwrites only `docs/media/recovery-demo.png` and `docs/media/recovery-demo.gif`. Inspect the PNG and all five GIF frames before committing. The social PNG is the retained generated artwork and is not recreated by this helper.
