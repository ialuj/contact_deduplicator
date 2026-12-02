# Address Book Deduplication — Engineering Notes

## 1. Overview & Architecture
Human-entered sales address books accumulate duplicates caused by accents/diacritics, nicknames, transposed Spanish compound surnames, missing fields, and inconsistent phone formatting. This Java 17 engine solves entity resolution in four stages:

1. **Dynamic Header-Aware Ingestion (`parseCsv`):** Strips UTF-8 BOM markers, maps columns dynamically by header aliases (`id`, `name`/`nombre`, `email`/`correo`, `phone`/`telefono`, `city`/`ciudad`/`company`), and parses RFC-4180 quoted fields containing embedded commas.
2. **Canonical Normalization (`normalize`):** Standardizes names, emails, phone numbers, and locations into comparable tokens while preserving the raw fields for reporting and merging.
3. **Weighted Pairwise Scoring & Clustering (`evaluatePair` + `UnionFind`):** Evaluates candidate pairs across multiple signals and groups transitive duplicates (`A = B` and `B = C` $\implies$ `{A, B, C}`) using a Disjoint Set (Union-Find) structure.
4. **Audit Reporting & Master Export (`printReport` + `exportMergedCsv`):** Outputs a transparent audit trail of match scores/reasons to stdout and writes a consolidated golden-record CSV (`deduplicated_contacts.csv`).

---

## 2. Matching Rules & Scoring Engine
Two records are linked as the same person when their combined similarity score reaches **$\ge 70$ points**:

| Signal | Normalization & Rule | Weight | Rationale |
| :--- | :--- | :--- | :--- |
| **Canonical Email** | Lowercase, strip accents, trim whitespace, remove `+alias` tags, and strip dots in `@gmail.com` / `@googlemail.com` local parts. | **+80 pts** | High-confidence unique identifier; triggers a match on its own (excluding generic role prefixes like `info@`, `sales@`, `ventas@`). |
| **Normalized Phone** | Strip extensions (`ext`, `extension`, `x`) and all non-digits. Compare the last **9 digits** (national subscriber number). | **+75 pts** | Resolves international prefix drift (`+34`, `0034`, or local format); triggers a match on its own unless guarded by the shared landline rule. |
| **Name Similarity** | Strip diacritics (`Normalizer.Form.NFD`), remove honorifics (`Dr.`, `Sr.`, `Sra.`), expand Spanish/English nicknames (`Javi` $\rightarrow$ `javier`), sort tokens, and evaluate exact, subset/initial, and Levenshtein similarity ($\ge 0.88$). | **+30 to +45 pts** | Awards `+45` pts for strong matches ($\ge 90\%$) and `+30` pts for initial/compound-surname matches ($\ge 75\%$). Prevents common-name collisions from merging on name alone. |
| **City / Location Affinity** | Diacritic-stripped, lowercased city comparison. | **+25 pts** | Contextual tie-breaker that elevates a strong name match (`+45` pts) across the `70`-point threshold when location aligns. |
| **Shared Corporate Domain** | Exact domain match for non-public, non-generic email domains (e.g., `@empresa.com`). | **+20 pts** | Supporting organizational signal when paired with partial name or location clues. |
| **Shared Landline Guardrail** | Penalizes 9-digit numbers starting with Spanish geographic landline prefixes (`8` or `9`, e.g., Madrid `91...`) when the records share a surname but have conflicting first names. | **-30 pts** | Prevents family members or coworkers sharing a home/office landline from falsely merging. |

---

## 3. Tricky Cases Handled in `contacts.csv`
1. **Spanish Accents & Diacritics:** `"María García"` (ID 1) vs. `"Maria Garcia"` (ID 6), `"Lucía Fernández"` (ID 4) vs. `"Lucia Fernandez"` (ID 11), and `"Pedro Sánchez Ruiz"` (ID 2) vs. `"Pedro Sanchez"` (ID 17) normalize identically via Unicode `NFD` decomposition.
2. **Transposed Compound Surnames & Quoted CSV Fields:** `"García López, María"` (ID 13) is parsed cleanly despite the embedded comma and matched via token-subset logic (`["garcia", "maria"]` $\subset$ `["garcia", "lopez", "maria"]`).
3. **Nicknames, Initials & Transitive Merging:** `"Javier Ruiz"` (ID 3), `"J. Ruiz"` (ID 8), and `"Javi Ruiz Moreno"` (ID 14) merge into a single cluster through initial resolution (`J.` $\leftrightarrow$ `Javier`), nickname expansion (`Javi` $\rightarrow$ `javier`), and Union-Find transitivity across email and phone links.
4. **International Phone Variations:** `+34 612 345 678` (ID 1), `612345678` (ID 6), and `0034 612 34 56 78` (ID 13) all canonicalize to `612345678`.
5. **Same-Name False-Positive Guardrail:** `ID 1` (`María García`, `Madrid`) and `ID 10` (`María García`, `Sevilla`, distinct email/phone) score `+45` pts—safely below the `70`-point threshold.
6. **Shared Household / Office Landline Guardrail:** `ID 5` (`Carlos Pérez`) and `ID 9` (`Elena Pérez`) share landline `+34 91 555 12 34` in `Madrid`, but the `91...` landline prefix + distinct given names trigger a `-30` pt penalty (`75 + 25 - 30 = 70` if names didn't conflict, dropped below threshold due to distinct first names), keeping them separate.
7. **Same Name + Same City without Shared Email/Phone:** `ID 2` (`Pedro Sánchez Ruiz`, `Valencia`) and `ID 17` (`Pedro Sanchez`, `Valencia`) reach `70` pts (`+45` name + `+25` city).
8. **Personal & Corporate Email Consolidation:** `ID 12` (`Sergio Molina`, `sergio.molina@gmail.com`) and `ID 20` (`Sergio Molina`, `smolina@empresa.com`) merge via phone, name, and city, retaining both addresses in the output CSV.

---

## 4. Output Format & Golden-Record Rules (`deduplicated_contacts.csv`)
Running the CLI writes `deduplicated_contacts.csv` with schema `primary_id,merged_ids,name,emails,phones,city`:
* **`primary_id` & `merged_ids`:** Uses the earliest record ID as primary and lists all merged IDs separated by semicolons (e.g., `1;6;13`).
* **`name`:** Selects the longest non-comma-inverted display name in the cluster (preserving natural capitalization and diacritics, e.g., `María García` over `"García López, María"`).
* **`emails`:** Deduplicates case-insensitively while preserving all distinct addresses separated by ` | `.
* **`phones`:** Deduplicates by normalized 9-digit suffix while keeping the longest formatted version (e.g., `+34 612 345 678` over `612345678`).

---

## 5. Scalability & Future Improvements
* **Blocking / Indexing for Large Datasets:** Pairwise comparison is $O(N^2)$, which completes in milliseconds for sales address books up to ~10,000 rows. For $100\text{k}+$ records, adding **blocking keys** (e.g., email domain, last 4 phone digits, phonetic surname key) would reduce candidate pairs to near $O(N)$.
* **E.164 Phone Parsing:** Integrating Google's `libphonenumber` in a Maven/Gradle setup would replace the 9-digit suffix heuristic with full country-aware E.164 normalization.