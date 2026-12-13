# Data-use matrix for candidate public datasets (#1037)

**Status: inventory only.** Nothing was downloaded, requested or transferred. Every entry below comes
from reading the dataset's public project page on 2026-12-13. A "not stated" cell means that page
does not say; it is **unverified** and must be read as "not permitted until a signed agreement says
otherwise". This document is not legal advice and grants no rights. The repository owner decides on
any request, and authorization and license checks happen **before** any data is opened.

Uses are kept separate because each needs its own permission:

- **Commercial QA**: evaluating a product SDK (this repository's use).
- **Research**: non-commercial evaluation and publication.
- **Training**: fitting or tuning any model, threshold or mapping on the data (also forbidden for the
  locked qualification partition by protocol v2).
- **Redistribution**: putting any part, derivative or per-frame output in Git, CI or a release.

## Matrix

| Dataset (public page) | Commercial QA | Research | Training | Redistribution | Access |
|---|---|---|---|---|---|
| [NeRSemble benchmark](https://kaldir.vc.cit.tum.de/nersemble_benchmark/) | Not stated (unverified) | Not stated on the benchmark page; it says the data follows the NeRSemble dataset Terms of Use, which the page does not reproduce (unverified) | Not stated (unverified) | Not stated (unverified) | Access request form; approval needed before download |
| [BP4D-Spontaneous / BP4D+ (Binghamton 3DFE family)](https://www.cs.binghamton.edu/~lijun/Research/3DFE/3DFE_Analysis.html) | Not granted by the page: "for any profit/commercial use" the page says to contact the authors | Non-profit research only, after a written agreement signed by the recipient and the research administration office; students are not eligible recipients | Not stated (unverified) | Not stated (unverified) | Signed agreement; BP4D+ is shipped on a provided hard drive |
| [Express4D](https://jaron1990.github.io/Express4D/) | Not stated (unverified) | Not stated (unverified) | Not stated (unverified) | Not stated (unverified); the CC BY-SA 4.0 notice on the page covers the website, not the dataset | Dataset request form |

## Fitness for independent-reference evaluation

| Dataset | Modalities and timing (as stated) | Independent labels | Participants (as stated) | Failure coverage | Fit for #1037 |
|---|---|---|---|---|---|
| NeRSemble benchmark | 13 synchronized video streams for 5 head sequences in the benchmark; one frontal camera for the monocular task; 3D point clouds from 16 views; frame rate and depth sensor not stated | FLAME tracking fitted to multi-view point clouds (a model fit, not human annotation); posed/neutral point clouds as evaluation reference | Not stated on the benchmark page | Not stated | Possible calibrated-geometry reference for aperture/head pose only after verifying calibration and synchronization; RGB only (no RGB-D stratum stated) |
| BP4D-Spontaneous | 2D and 3D videos per task | Frame-level FACS action units manually annotated | 41 (23 women, 18 men) | Spontaneous tasks; occlusion/lighting coverage not stated | AU occurrence/intensity are human labels (event and intensity truth candidates); geometric apertures would need calibrated 3D, to be verified; 2D+3D is a separate stratum from RGB |
| BP4D+ | Synchronized 3D, 2D, thermal and physiological sequences | Not detailed on the page for BP4D+ itself | 140 (58 male, 82 female) | Not stated | As BP4D, pending the agreement's terms |
| Express4D | 61 ARKit blendshape coefficients per frame at 60 fps, recorded with Live Link Face on an iPhone TrueDepth camera, stored as CSV with a text prompt | None independent: coefficients are an estimator's output and the prompts were generated with ChatGPT | 18 | Not stated | **Not independent ground truth and not RGB-D data.** At most an ARKit reference comparator; never a truth source under protocol v2 |

## Consequences

- No candidate dataset is currently cleared for commercial QA, training or redistribution, so none
  may be used here without a new owner decision and a written license that covers the use.
- Nothing from these datasets may enter Git, hosted CI or a report except safe aggregates allowed by
  the license. Only constructed synthetic fixtures are public.
- Express4D-style ARKit coefficients can only ever appear as `reference_comparators`.
