# Address Book Deduplication — Engineering Notes

## 1. Matching Rules & Scoring Engine
Because human-entered CRM data contains typos, nicknames, and formatting drift, exact string matching fails. This solution uses **multi-signal weighted scoring** paired with **Union-Find (Disjoint Set)** clustering to group transitive duplicates.

Two contacts are flagged as the same person if their similarity score reaches **>= 70 points**:

| Signal | Rule / Normalization | Weight | Rationale |
| :--- | :--- | :--- | :--- |
| **Canonical Email** | Lowercase, strip whitespace, strip `+alias` tags, and remove dots in `@gmail.com` / `@googlemail.com` local parts. | **+80 pts** | High-confidence unique identifier. Triggers an immediate match on its own. |
| **Normalized Phone** | Strip all non-digits (`+`, `-`, `(`, `)`, spaces). Compare the last **9 digits** (or full string if shorter). | **+75 pts** | Handles country code omissions (e.g., `+1-555-0199` vs. `555.0199`). Triggers a match on its own unless numbers are too short. |
| **Name Similarity** | Lowercase, strip honorifics (`Mr.`, `Dr.`), remove punctuation, sort tokens alphabetically, and compute **Jaro-Winkler / Levenshtein** similarity + nickname/initial resolution. | **Up to +45 pts** | Prevents false positives on common names (e.g., two different "John Smiths"), while tipping borderline records over the threshold when combined with domain/company clues. |
| **Company / Email Domain** | Extract non-public email domain (ignoring `gmail.com`, `yahoo.com`, `outlook.com`, `hotmail.com`) or normalize company name (`Inc`, `LLC`, `Corp` stripped). | **+30 pts** | Strong supporting signal when paired with a partial name match (e.g., `J. Doe` at `@acme.io` + `Johnathan Doe` at `Acme Corp`). |

---

## 2. Tricky Cases Handled
1. **Reversed Name Order & Middle Initials:** `"Smith, John A."` and `"John Smith"` normalize to sorted tokens `["john", "smith"]` after stripping single-letter middle initials.
2. **Common Nicknames:** Mapped via an alias dictionary (`Bob` $\leftrightarrow$ `Robert`, `Bill` $\leftrightarrow$ `William`, `Liz` $\leftrightarrow$ `Elizabeth`, `Mike` $\leftrightarrow$ `Michael`, `Dave` $\leftrightarrow$ `David`, `Chris` $\leftrightarrow$ `Christopher`, `Sam` $\leftrightarrow$ `Samantha`/`Samuel`).
3. **Gmail Dot & Sub-addressing Tricks:** `john.doe+sales@gmail.com` and `johndoe@gmail.com` canonicalize to `johndoe@gmail.com`.
4. **Phone Formatting & Country Codes:** `(212) 555-0142`, `+1 212.555.0142`, and `2125550142 ext 4` all normalize cleanly to the core subscriber number (`2125550142`) after stripping extensions (`ext`, `x`).
5. **Transitive Duplicates (A = B, B = C $\implies$ A = C):** Handled via Union-Find. If Contact 1 shares an email with Contact 2, and Contact 2 shares a phone number with Contact 3, all three merge into a single cluster even though Contact 1 and Contact 3 share no fields directly.
6. **CSV Quoting Edge Cases:** Custom RFC-4180 compliant parser handles commas inside quoted fields (e.g., `"Doe, Jane"` or `"Acme, Inc."`).
7. **Shared Family/Generic Info Guardrails:** Generic emails (`info@`, `sales@`, `admin@`) are penalized/ignored for auto-merging so different reps at the same company don't falsely merge.

---

## 3. Trade-offs & Future Production Improvements
* **Time Complexity:** Currently $O(N^2)$ pairwise comparison, which runs in milliseconds for typical sales address books (< 10,000 rows). For 1M+ rows, we would introduce **Blocking / Canopy Clustering** (indexing by Soundex/Metaphone of last name, email domain, and last 4 phone digits) to reduce comparisons to near $O(N)$.
* **International Phone Parsing:** In a production Maven/Gradle build, Google's `libphonenumber` would replace the regex/suffix phone normalizer for strict E.164 validation across countries.