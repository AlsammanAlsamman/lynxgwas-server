# Lupus (SLE) as the seventh corpus disease (from 2026-11-20)

The user asked (2026-11-20) to run the lupus data fully, update the multi-disease analysis, the full analysis of the
new data, the article and the example data. The corpus goes from 30 datasets / 6 diseases to **35 datasets /
7 diseases** (5 per disease).

## The five datasets (all with genome-wide loci; chosen with the user)

| Project id | Study | Ancestry | Cases / controls | Source file | Build |
|---|---|---|---|---|---|
| sle-src-bentham2015 | Bentham 2015, GWAS stage | EUR | 4,036 / 6,959 | GCST003156 harmonised | GRCh37 |
| sle-src-julia2018 | Julià 2018, Spanish GWAS | EUR (Spanish) | 907 / 1,524 | GCST005831 Spain_Results.zip | GRCh37 |
| sle-src-finngen-r12 | FinnGen R12 SLE_FG | EUR (Finnish) | 1,306 / 372,273 | finngen_R12_SLE_FG.gz | GRCh38 → lifted |
| sle-src-wang2021 | Wang 2021, Han Chinese | **EAS** | 4,222 / 8,431 | GCST90011866 harmonised | GRCh37 |
| sle-src-verma2024 | Verma 2024, MVP European | EUR | 1,013 / 449,940 | GCST90476183 | GRCh38 → lifted |

Removed with the user: Julià 2018 combined with Bentham, Wang 2021 trans-ancestry, Sakaue 2021 BBJ (no loci) and
meta, Langefeld 2017, MVP multi-ancestry. Bentham/Julià N: 4,036 + 907 = 4,943 and 6,959 + 1,524 = 8,483 are
Julià's meta-analysis totals (GCST005831). Julià's OR is for `AlleleB` (checked against Bentham: all 6,225 shared
SNPs at P < 1e-6 / 1e-3 agree in sign after the fix, 0 before). Prevalence 0.001 (liability-scale h2).

## Decisions (the user chose "EAS panel, keep Wang")

- Wang 2021 gets an East Asian 1000 Genomes panel (504 EAS samples, same recipe as the EUR panel) and the EAS
  HapMap3 LD scores (Zenodo 7768714, `1000G_Phase3_EAS_weights_hm3_no_MHC`) for its own analyses.
- Wang joins the Serpent Plot and Gene Constellation of the 35-dataset run, but **not mvSuSiE**: joint fine-mapping
  uses one LD panel, so datasets of another ancestry than the run's panel are left out (new rule in the code).
- The causal-SNP ranking model stays at 1.3 (no retraining); every dataset is rescored against the new run.
- Commits, pushes, PyPI and the IT folder still wait for the user's go.

## Phases and status

| # | Phase | Status |
|---|---|---|
| 0 | References: EAS panel `<EAS panel folder>/eas_grch37` (46,166,191 variants, 504 founders); EAS LD scores in `resources/ldsc/eas_w_ld_chr` (installed by `setup --only ldscores-eas`) | done |
| 1 | Code, both editions: `RefBuild.ldscDir(build, ancestry)` (EAS LD scores for EAS data; LDSC, sample-size check, ranking features); LDSC JSON names its LD-score set; mvSuSiE leaves out other-ancestry datasets (unit counts and per-run, with a reason); setup items `panel-eas-grch37` and `ldscores-eas` (`buildPanel` takes `population`/`samples`; unpack step `untar-flat`). Tests: desktop 38 suites, server 36 pass | done |
| 2 | Conversion `disease-demos/conv_sle.py` → `disease-demos/sle_extra/*_grch37.tsv`; direction check of every file against Bentham (Julià's OR is for AlleleB, fixed; Wang agrees outside the MHC) | done |
| 3 | Projects (`disease-demos/create_sle.py`), then per dataset through the desktop app (port 8766, corpus workspace): loci, processing, inputs, SuSiE / FINEMAP / COJO / MAGMA / local h2, LDSC, sample-size check, regulatory enrichment (driver `disease-demos/sle_pipeline.py`, resumable). Loci: Bentham 40, Julià 7, FinnGen 12, Wang 35, Verma 4 | done |
| 4 | Multi-disease: new cross-dataset run of the 35 datasets (EUR panel), mvSuSiE within and cross, causal-SNP ranking of all 35 against the new run. Run 0639ba6e: 894 loci; mvSuSiE within 504/554, cross 143/201; training run 2bef0a30 (29 datasets), training table 182 dataset-loci | done |
| 5 | Additions on 35: QQ + gnomAD, L2G, PCHi-C, sample-overlap matrix (within lupus and across diseases), meta-analysis demo for lupus (METAL on the 4 EUR datasets: 53 loci, 19 new; MR-MEGA not possible: only 2 lupus files report allele frequencies). L2G and PCHi-C are lookups, nothing to rerun | done |
| 6 | Article: analysis scripts and tables/figures from the new run (`final30_ids.json` → the 35 ids, run id), numbers registry, supplement; text as SciWeave proposals (30 → 35 datasets, 6 → 7 diseases, every moved number). P50-P62 proposed; with all applied the article grows to 11 pages (body to page 9) | proposed |
| 7 | Example data pack v4 from the new run (`scripts/export_example_data.py`), import test; IT folder rebuilt but not shipped. v4 built (35 projects, 756 MB, sha256 43ad68e7...), import-tested; IT guide updated; IT folder not built (needs COMMIT_AFTER_PUSH, i.e. the push) | done (shipping waits for your go) |

Time: about 1 h per dataset (phase 3), 3 h for phase 4, then the scripts. Heavy jobs run one at a time.

## Notes during the run

- 2026-11-20 17:04 and 20:03: Claude Code stopped the driver under memory pressure. The server now runs detached with
  G1 settings that return heap (`-XX:G1PeriodicGCInterval=60000 -XX:MaxHeapFreeRatio=30`). The 20:03 restart's
  clean-up ended four in-flight within-disease units (loci 509 cad, 514 ra, 515 ibd, 517 t2d: "mvSuSiE produced no
  result"); they are rerun after the cross batch, before the final ranking pass of sle_training.py. The driver no
  longer cleans up tool processes during joint steps.
- Joint run 0639ba6e: 894 aligned loci; mvSuSiE within 554 units, 500 ok, 46 too few shared SNPs, 4 with fewer than
  two datasets, 4 interrupted (above).
