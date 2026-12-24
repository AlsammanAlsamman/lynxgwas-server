# Additions plan, November 2026 (Dr. Nath's tool list)

Started 2026-11-18. The ideas and their reasons are in the article's Additions tab
(`LYNXgwas-paper/additions/additions.tsv`, made by `scripts/manuscript/additions/additions_register.py`).
Status is updated here as each item lands. Every item goes into both editions (desktop `LYNXgwas` and server
`lynxgwas-server`), then into the 30-dataset analysis, the example-data pack and the article.

## Decisions (defaults taken; the author can change them)

- Databases are downloaded once as data packs (listed in `config/required_data.json`, installed by `setup`,
  reported by `check`); no web API is called during an analysis for these items.
- gnomAD frequencies: gnomAD v2.1.1 genomes (GRCh37), PASS biallelic SNVs with AF >= 0.001 overall or in afr, amr,
  eas, fin or nfe; per-population AF and rsID. GRCh38 positions by lifting with the UCSC chain already shipped
  (same samples in both builds). No South Asian group in v2.1.1 genomes.
- Gene constraint (pLI, LOEUF) is shown as gene-table columns; it is not added to the gene or SNP score, so the
  ranking model (snp_rank v1.4) and the article's numbers do not move.
- METAL and MR-MEGA are implemented in Java inside LYNXgwas (no Windows binaries exist for either; the server
  image would need two more tools). Fixed-effect inverse-variance and sample-size schemes, Cochran Q and I2
  (METAL); axes of genetic variation from allele-frequency distances and the meta-regression with ancestry and
  residual heterogeneity (MR-MEGA). Both are checked against the published tools' output on the SLE study's
  METAL-9 / MR-MEGA-9 inputs before release.
- Meta-analysis is refused when the sample-overlap check finds overlapping datasets, unless the user overrides.
- Open Targets L2G and credible sets from one pinned Platform release (Parquet converted to TSV when the pack
  is built); the live API client stays only as an option the user turns on.
- Promoter-capture Hi-C: Javierre et al. 2016 (17 blood cell types, CHiCAGO >= 5), shown with the scE2G links.
- Not now: RegulomeDB (no full score file confirmed), HaploReg motifs, SNP-CRISPR (kept as ideas).

## Phases

| # | Work | Desktop | Server | Status |
|---|---|---|---|---|
| 0 | Plan; feature branches `additions-2026-11` in both repos | | | done |
| 1 | QQ plot for every GWAS (95% band, lambda GC; thinned points; PNG/SVG export) | done | done | done, tested. Also fixed: P < 2.2e-16 was dropped from lambda/QQ and from OR-to-SE (1 - p/2 rounded to 1) |
| 2a | gnomAD AF pack: `scripts/packs/build_gnomad_af.py` (stream, about 3 h), then `java GnomadAf index` (BGZF + tabix); GRCh38 queries lifted to GRCh37 | done | done | done: 54.6M SNVs, 1.16 GB + .tbi in resources/gnomad (not in git or the wheel) |
| 2b | gnomAD constraint pack (v4.1 by gene) | done | done | done: gene_data/gnomad_v4.1_constraint.tsv (18,131 genes, 1.1 MB), in git and the pip bundle |
| 2c | Open Targets L2G + credible-set pack (pinned release 26.09) | done | done | done: ot_l2g_26.09 (2.86M variants, 27 MB) and ot_e2g_26.09 (48.8M intervals, 462 MB), tabix-indexed |
| 2d | PCHi-C pack (Javierre 2016), lifted GRCh38 copy | done | done | done: regulatory_links/pchic (17 cell types, 38 MB), scE2G format; not in the pip wheel (size) |
| 2e | Packs in `required_data.json`; `setup` / `check` | done | done | gnomad-af and pchic items added (URLs = GitHub release data-2026-11, to create with the author's go) |
| 3a | gnomAD AF in SNP tables; EAF vs gnomAD check in QC (flipped / mislabelled alleles, ancestry mismatch) | done | done | done: QC dialog check (FinnGen RA best fit = fin, r 0.9992); gnomAD column in the ranking table |
| 3b | Constraint columns in the gene table | done | done | done: pLI, LOEUF in the MAGMA table; /api/gene-constraint |
| 3c | L2G from the pack (API off by default) | done | done | code done: the endpoint uses the pack when installed, the API only without it; reply says which |
| 3d | PCHi-C links in variant-to-gene and the locus view | done | done | done: second source in Sce2gLinks, preset 'pchic'; 'all' stays scE2G so existing results do not move |
| 4 | Meta-analysis (METAL IVW / sample-size schemes, MR-MEGA) into a new project; sample-overlap guard | done | code done, not run on a server yet | MetaAnalysis.java; matches numpy to output precision on synthetic data (swaps, strand flips); null-Z overlap matches the article's sample_overlap.tsv (T2D 0.34 vs 0.37, RA 0.25 vs 0.29). Running the published METAL/MR-MEGA binaries for a side-by-side check was blocked by the permission check: needs the author's go |
| 5 | Port everything to the server edition; build, tests, UI | | done | every item ported as it was built; both test suites pass; meta-analysis via /api/my/meta-analysis (owner's datasets, job limiter, quota) |
| 6 | 30-dataset analysis: QQ grid, EAF-vs-gnomAD table, L2G file vs API, PCHi-C support, meta-analysis demo on non-overlapping sets | | | done except PCHi-C enrichment (not run). Results in LYNXgwas-paper/revision/additions. QC ran out of memory at 54M SNPs (Nam 2026): fixed with primitive arrays in GwasQc (both editions). L2G: API query reads only the first 25 credible sets (default page); the pack reads all |
| 7 | Example data pack v3 (server import + desktop/Zenodo), IT guide, checksums | | | built from run 72c832a5 with the QQ/gnomAD caches; meta-demo projects left out (--skip) pending the author's call on redistributing meta-analysed sumstats |
| 8 | Article: Methods, Results, supplement (QQ grid, AF check table), Data availability; SciWeave proposals | | | proposed: P39 references, P40 Methods, P41 Results, P42 Table 1, P43 supplement (Figure S13, Table S6), P44 Data availability |
| 4b | Sample-overlap matrix (2026-11-20): `SampleOverlap.java` (null-Z correlation on HapMap3 SNPs, |Z| < 2, matched by rsID so GRCh37 and GRCh38 mix; profile cached per project in `cache/null_z_hm3.bin`). Home-page button (desktop) / Compare datasets menu (server): matrix by disease, within-disease or all pairs; offered for the new dataset after an upload | done | done | done, tested: unit test; Java = article Python script on IBD pairs (identical r and SNP counts); RA within ≤ 0.042 as in the article; Stahl/ra-demo 0.49 (Python 0.52: Java also uses the 299k Stahl rows without SE, Z from P and sign of beta). Server: /api/my/sample-overlap, own datasets only, results in each project's sample_overlap.json; isolated end-to-end run passed. Note: the meta-analysis guard still uses its own estimate (all shared SNPs, |Z| < 1.96), so Liu 2015 / FinnGen reads 0.10 there and 0.09 in the matrix |
| 9 | Commits, server master push, PyPI 0.8.0, IT redeploy request (each with the author's go) | | | |

## Notes

- The SLE study's METAL-9 / MR-MEGA-9 per-cohort inputs are not on this machine (only outputs), so the planned
  validation on SLE needs those inputs from the cluster.
- MR-MEGA output projects carry beta_0 / se_0 (the effect at the origin of the axes) as beta / se; the sample-size
  scheme writes Z as beta with se = 1. Both are noted in the project description and meta_report.json.

## Rules for this work

- Heavy jobs one at a time (the gnomAD download is the exception; it is network-bound).
- Never rebuild `bin/` while the desktop app runs; compile in a worktree.
- Article text only through SciWeave proposals; numbers from generated tables.
- No commit, push, PyPI upload or message to IT without the author's go.
