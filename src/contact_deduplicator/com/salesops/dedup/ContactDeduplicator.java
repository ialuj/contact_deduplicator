package contact_deduplicator.com.salesops.dedup;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class ContactDeduplicator {

    private static final int MATCH_THRESHOLD = 70;
    private static final Pattern CSV_SPLIT_PATTERN = Pattern.compile(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)");

    private static final Set<String> PUBLIC_EMAIL_DOMAINS = Set.of(
            "gmail.com", "googlemail.com", "yahoo.com", "outlook.com", "outlook.es",
            "hotmail.com", "hotmail.es", "icloud.com", "aol.com", "protonmail.com"
    );

    private static final Set<String> GENERIC_EMAIL_PREFIXES = Set.of(
            "info", "sales", "support", "contact", "admin", "hello", "office", "ventas"
    );

    private static final Set<String> HONORIFICS = Set.of(
            "mr", "mrs", "ms", "miss", "dr", "dra", "prof", "sr", "sra", "srta", "don", "dona", "jr", "ii", "iii"
    );

    private static final Map<String, String> NICKNAME_MAP = Map.ofEntries(
            Map.entry("javi", "javier"),
            Map.entry("paco", "francisco"), Map.entry("fran", "francisco"),
            Map.entry("pepe", "jose"),
            Map.entry("lola", "dolores"),
            Map.entry("dani", "daniel"), Map.entry("danny", "daniel"),
            Map.entry("alex", "alejandro"),
            Map.entry("nach", "ignacio"), Map.entry("nacho", "ignacio"),
            Map.entry("maite", "teresa"),
            Map.entry("bob", "robert"), Map.entry("bobby", "robert"), Map.entry("rob", "robert"),
            Map.entry("bill", "william"), Map.entry("billy", "william"), Map.entry("will", "william"),
            Map.entry("liz", "elizabeth"), Map.entry("beth", "elizabeth"),
            Map.entry("mike", "michael"),
            Map.entry("dave", "david"),
            Map.entry("chris", "christopher"),
            Map.entry("sam", "samuel"),
            Map.entry("jim", "james"),
            Map.entry("tom", "thomas")
    );

    public record RawContact(
            String id,
            String name,
            String email,
            String phone,
            String city
    ) {}

    public record NormalizedContact(
            RawContact raw,
            List<String> nameTokens,
            String canonicalEmail,
            String emailDomain,
            boolean isPublicOrGenericEmail,
            String normalizedPhone,
            String normalizedCity
    ) {}

    public record MatchEvidence(
            String idA,
            String idB,
            int score,
            List<String> reasons
    ) {}

    private record NameMatchResult(
            double similarity,
            boolean conflictingFirstNames
    ) {}

    private static class UnionFind {
        private final int[] parent;

        UnionFind(int size) {
            parent = new int[size];
            for (int i = 0; i < size; i++) {
                parent[i] = i;
            }
        }

        int find(int x) {
            if (parent[x] != x) {
                parent[x] = find(parent[x]);
            }
            return parent[x];
        }

        void union(int x, int y) {
            int rootX = find(x);
            int rootY = find(y);
            if (rootX != rootY) {
                parent[rootY] = rootX;
            }
        }
    }

    public static void main(String[] args) throws IOException {
        Path inputCsv = args.length > 0 ? Path.of(args[0]) : Path.of("contacts.csv");
        Path outputCsv = args.length > 1 ? Path.of(args[1]) : Path.of("deduplicated_contacts.csv");

        if (!Files.exists(inputCsv)) {
            System.err.println("File not found: " + inputCsv.toAbsolutePath());
            System.exit(1);
        }

        List<RawContact> rawContacts = parseCsv(inputCsv);
        List<NormalizedContact> normalized = rawContacts.stream()
                .map(ContactDeduplicator::normalize)
                .toList();

        UnionFind uf = new UnionFind(normalized.size());
        Map<Integer, List<MatchEvidence>> pairEvidence = new HashMap<>();

        for (int i = 0; i < normalized.size(); i++) {
            for (int j = i + 1; j < normalized.size(); j++) {
                MatchEvidence evidence = evaluatePair(normalized.get(i), normalized.get(j));
                if (evidence.score() >= MATCH_THRESHOLD) {
                    uf.union(i, j);
                    pairEvidence.computeIfAbsent(i, k -> new ArrayList<>()).add(evidence);
                }
            }
        }

        Map<Integer, List<Integer>> clusters = new LinkedHashMap<>();
        for (int i = 0; i < normalized.size(); i++) {
            int root = uf.find(i);
            clusters.computeIfAbsent(root, k -> new ArrayList<>()).add(i);
        }

        printReport(normalized, clusters, pairEvidence);
        exportMergedCsv(outputCsv, normalized, clusters);
        System.out.println("Exported deduplicated contacts to: " + outputCsv.toAbsolutePath());
    }

    // --- Normalization Pipeline ---

    private static String stripAccents(String input) {
        if (input == null) return "";
        String normalized = Normalizer.normalize(input, Normalizer.Form.NFD);
        return normalized.replaceAll("\\p{InCombiningDiacriticalMarks}+", "");
    }

    private static NormalizedContact normalize(RawContact raw) {
        List<String> nameTokens = normalizeName(raw.name());
        String email = stripAccents(raw.email()).trim().toLowerCase(Locale.ROOT);
        String canonicalEmail = "";
        String domain = "";
        boolean isPublicOrGeneric = false;

        int atIdx = email.indexOf('@');
        if (atIdx > 0 && atIdx < email.length() - 1) {
            String local = email.substring(0, atIdx);
            domain = email.substring(atIdx + 1);

            if (GENERIC_EMAIL_PREFIXES.contains(local) || PUBLIC_EMAIL_DOMAINS.contains(domain)) {
                isPublicOrGeneric = true;
            }

            int plusIdx = local.indexOf('+');
            if (plusIdx > 0) {
                local = local.substring(0, plusIdx);
            }

            if (domain.equals("gmail.com") || domain.equals("googlemail.com")) {
                local = local.replace(".", "");
                domain = "gmail.com";
            }
            canonicalEmail = local + "@" + domain;
        }

        String phone = normalizePhone(raw.phone());
        String city = stripAccents(raw.city()).trim().toLowerCase(Locale.ROOT);

        return new NormalizedContact(
                raw, nameTokens, canonicalEmail, domain, isPublicOrGeneric, phone, city
        );
    }

    private static List<String> normalizeName(String rawName) {
        if (rawName == null || rawName.isBlank()) return List.of();

        String cleaned = stripAccents(rawName).toLowerCase(Locale.ROOT)
                .replaceAll("[\"'.,()\\-]", " ")
                .trim();

        String[] parts = cleaned.split("\\s+");
        List<String> tokens = new ArrayList<>();

        for (String part : parts) {
            if (part.isBlank() || HONORIFICS.contains(part)) continue;
            String canonical = NICKNAME_MAP.getOrDefault(part, part);
            tokens.add(canonical);
        }

        Collections.sort(tokens);
        return tokens;
    }

    private static String normalizePhone(String rawPhone) {
        if (rawPhone == null || rawPhone.isBlank()) return "";
        String withoutExt = rawPhone.toLowerCase(Locale.ROOT)
                .replaceAll("(ext|extension|x)\\s*\\d+.*$", "");
        String digits = withoutExt.replaceAll("\\D", "");
        if (digits.length() < 7) return "";
        return digits.length() > 9 ? digits.substring(digits.length() - 9) : digits;
    }

    // --- Scoring Engine ---

    private static MatchEvidence evaluatePair(NormalizedContact a, NormalizedContact b) {
        int score = 0;
        List<String> reasons = new ArrayList<>();

        // 1. Canonical Email Check (+80)
        if (!a.canonicalEmail().isEmpty() && a.canonicalEmail().equals(b.canonicalEmail())) {
            String local = a.canonicalEmail().split("@")[0];
            if (!GENERIC_EMAIL_PREFIXES.contains(local)) {
                score += 80;
                reasons.add("Exact canonical email (" + a.canonicalEmail() + ") [+80]");
            }
        }

        // 2. Normalized Phone Check (+75)
        boolean phoneMatches = !a.normalizedPhone().isEmpty() && a.normalizedPhone().equals(b.normalizedPhone());
        if (phoneMatches) {
            score += 75;
            reasons.add("Matching phone suffix (*" + a.normalizedPhone() + ") [+75]");
        }

        // 3. Name Similarity (up to +45)
        NameMatchResult nameMatch = computeNameSimilarity(a.nameTokens(), b.nameTokens());
        if (nameMatch.similarity() >= 0.90) {
            score += 45;
            reasons.add(String.format("Strong name match (%.0f%%) [+45]", nameMatch.similarity() * 100));
        } else if (nameMatch.similarity() >= 0.75) {
            score += 30;
            reasons.add(String.format("Partial/Initial/Compound name match (%.0f%%) [+30]", nameMatch.similarity() * 100));
        }

        // Guardrail: Spanish geographic landlines (starting with 8 or 9) shared by distinct given names
        if (phoneMatches && a.normalizedPhone().matches("^[89]\\d{8}$") && nameMatch.conflictingFirstNames()) {
            score -= 30;
            reasons.add("Shared landline with distinct given names guardrail [-30]");
        }

        // 4. City / Location Affinity (+25)
        if (!a.normalizedCity().isEmpty() && a.normalizedCity().equals(b.normalizedCity())) {
            score += 25;
            reasons.add("Same city (" + a.raw().city() + ") [+25]");
        }

        // 5. Private Corporate Domain Affinity (+20)
        if (!a.isPublicOrGenericEmail() && !b.isPublicOrGenericEmail()
                && !a.emailDomain().isEmpty() && a.emailDomain().equals(b.emailDomain())) {
            score += 20;
            reasons.add("Shared corporate domain (@" + a.emailDomain() + ") [+20]");
        }

        return new MatchEvidence(a.raw().id(), b.raw().id(), score, reasons);
    }

    private static NameMatchResult computeNameSimilarity(List<String> tokensA, List<String> tokensB) {
        if (tokensA.isEmpty() || tokensB.isEmpty()) return new NameMatchResult(0.0, false);

        String joinedA = String.join(" ", tokensA);
        String joinedB = String.join(" ", tokensB);
        if (joinedA.equals(joinedB)) return new NameMatchResult(1.0, false);

        List<String> shorter = tokensA.size() <= tokensB.size() ? tokensA : tokensB;
        List<String> longer = tokensA.size() <= tokensB.size() ? tokensB : tokensA;

        int matchedTokens = 0;
        boolean hasFullNonInitialMatch = false;

        for (String sTok : shorter) {
            for (String lTok : longer) {
                if (sTok.equals(lTok) || levenshteinSimilarity(sTok, lTok) >= 0.88) {
                    matchedTokens++;
                    if (sTok.length() > 1 && lTok.length() > 1) {
                        hasFullNonInitialMatch = true;
                    }
                    break;
                } else if ((sTok.length() == 1 || lTok.length() == 1) && sTok.charAt(0) == lTok.charAt(0)) {
                    matchedTokens++;
                    break;
                }
            }
        }

        if (matchedTokens == shorter.size() && hasFullNonInitialMatch) {
            double score = (shorter.size() == longer.size()) ? 0.92 : 0.85;
            return new NameMatchResult(score, false);
        }

        boolean sharedSurname = tokensA.stream().anyMatch(t -> t.length() > 2 && tokensB.contains(t));
        boolean conflictingFirst = sharedSurname && matchedTokens < shorter.size();

        return new NameMatchResult(levenshteinSimilarity(joinedA, joinedB), conflictingFirst);
    }

    private static double levenshteinSimilarity(String s1, String s2) {
        int maxLen = Math.max(s1.length(), s2.length());
        if (maxLen == 0) return 1.0;
        int dist = levenshteinDistance(s1, s2);
        return 1.0 - ((double) dist / maxLen);
    }

    private static int levenshteinDistance(String s1, String s2) {
        int[] prev = new int[s2.length() + 1];
        for (int j = 0; j <= s2.length(); j++) prev[j] = j;

        for (int i = 1; i <= s1.length(); i++) {
            int[] curr = new int[s2.length() + 1];
            curr[0] = i;
            for (int j = 1; j <= s2.length(); j++) {
                int cost = s1.charAt(i - 1) == s2.charAt(j - 1) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            prev = curr;
        }
        return prev[s2.length()];
    }

    // --- Dynamic Header-Aware CSV Parser ---

    private static List<RawContact> parseCsv(Path path) throws IOException {
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        if (lines.isEmpty()) return List.of();

        // Strip UTF-8 BOM if present
        String headerLine = lines.get(0).replace("\uFEFF", "").trim();
        String[] headers = CSV_SPLIT_PATTERN.split(headerLine, -1);

        int idIdx = findColumnIndex(headers, List.of("id", "contact_id"), 0);
        int nameIdx = findColumnIndex(headers, List.of("name", "full_name", "fullname", "nombre"), 1);
        int emailIdx = findColumnIndex(headers, List.of("email", "e-mail", "mail", "correo"), 2);
        int phoneIdx = findColumnIndex(headers, List.of("phone", "telephone", "mobile", "tel", "telefono"), 3);
        int cityIdx = findColumnIndex(headers, List.of("city", "ciudad", "location", "company", "empresa"), 4);

        List<RawContact> contacts = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty()) continue;

            String[] cols = CSV_SPLIT_PATTERN.split(line, -1);
            contacts.add(new RawContact(
                    cleanField(cols, idIdx, String.valueOf(i)),
                    cleanField(cols, nameIdx, ""),
                    cleanField(cols, emailIdx, ""),
                    cleanField(cols, phoneIdx, ""),
                    cleanField(cols, cityIdx, "")
            ));
        }
        return contacts;
    }

    private static int findColumnIndex(String[] headers, List<String> candidates, int fallback) {
        for (int i = 0; i < headers.length; i++) {
            String h = headers[i].replace("\"", "").trim().toLowerCase(Locale.ROOT);
            if (candidates.contains(h)) {
                return i;
            }
        }
        return fallback;
    }

    private static String cleanField(String[] cols, int index, String fallback) {
        if (index < 0 || index >= cols.length) return fallback;
        String val = cols[index].trim();
        if (val.startsWith("\"") && val.endsWith("\"") && val.length() >= 2) {
            val = val.substring(1, val.length() - 1).replace("\"\"", "\"");
        }
        return val.isEmpty() ? fallback : val;
    }

    // --- Console Reporting & Master CSV Export ---

    private static void printReport(
            List<NormalizedContact> contacts,
            Map<Integer, List<Integer>> clusters,
            Map<Integer, List<MatchEvidence>> evidenceMap
    ) {
        System.out.println("===================================================================================");
        System.out.println(" ADDRESS BOOK DEDUPLICATION REPORT");
        System.out.println(" Total Records Scanned: " + contacts.size() + " | Unique People Identified: " + clusters.size());
        System.out.println("===================================================================================" + System.lineSeparator());

        int duplicateGroupCount = 0;

        for (List<Integer> memberIndices : clusters.values()) {
            if (memberIndices.size() < 2) continue;
            duplicateGroupCount++;

            System.out.printf("DUPLICATE CLUSTER #%d (%d records)%n", duplicateGroupCount, memberIndices.size());
            System.out.println("-----------------------------------------------------------------------------------");

            for (int idx : memberIndices) {
                RawContact c = contacts.get(idx).raw();
                System.out.printf("  [ID: %-2s] Name: %-22s | Email: %-26s | Phone: %-18s | City: %s%n",
                        c.id(), c.name(), c.email(), c.phone(), c.city());
            }

            System.out.println(System.lineSeparator() + "  Match Evidence:");
            for (int idx : memberIndices) {
                for (MatchEvidence ev : evidenceMap.getOrDefault(idx, List.of())) {
                    System.out.printf("    -> ID %s <-> ID %s (Score: %d): %s%n",
                            ev.idA(), ev.idB(), ev.score(), String.join("; ", ev.reasons()));
                }
            }
            System.out.println();
        }

        if (duplicateGroupCount == 0) {
            System.out.println("No duplicate contacts found above threshold (" + MATCH_THRESHOLD + ").");
        } else {
            System.out.println("Summary: Found " + duplicateGroupCount + " duplicate person cluster(s).");
        }
    }

    private static void exportMergedCsv(
            Path outputCsv,
            List<NormalizedContact> contacts,
            Map<Integer, List<Integer>> clusters
    ) throws IOException {
        List<String> outLines = new ArrayList<>();
        outLines.add("primary_id,merged_ids,name,emails,phones,city");

        for (List<Integer> memberIndices : clusters.values()) {
            List<RawContact> members = memberIndices.stream()
                    .map(idx -> contacts.get(idx).raw())
                    .toList();

            String primaryId = members.get(0).id();
            String mergedIds = members.stream()
                    .map(RawContact::id)
                    .collect(Collectors.joining(";"));

            String bestName = members.stream()
                    .map(RawContact::name)
                    .filter(n -> !n.isBlank() && !n.contains(","))
                    .max(Comparator.comparingInt(String::length))
                    .orElse(members.get(0).name());

            Set<String> seenEmails = new LinkedHashSet<>();
            List<String> emails = new ArrayList<>();
            for (RawContact m : members) {
                if (!m.email().isBlank() && seenEmails.add(m.email().trim().toLowerCase(Locale.ROOT))) {
                    emails.add(m.email().trim());
                }
            }

            Map<String, String> phonesByNorm = new LinkedHashMap<>();
            for (RawContact m : members) {
                if (m.phone().isBlank()) continue;
                String norm = normalizePhone(m.phone());
                String key = norm.isEmpty() ? m.phone().trim() : norm;
                phonesByNorm.compute(key, (k, existing) ->
                        (existing == null || m.phone().trim().length() > existing.length()) ? m.phone().trim() : existing
                );
            }

            String bestCity = members.stream()
                    .map(RawContact::city)
                    .filter(c -> !c.isBlank())
                    .max(Comparator.comparingInt(String::length))
                    .orElse("");

            outLines.add(String.join(",",
                    escapeCsv(primaryId),
                    escapeCsv(mergedIds),
                    escapeCsv(bestName),
                    escapeCsv(String.join(" | ", emails)),
                    escapeCsv(String.join(" | ", phonesByNorm.values())),
                    escapeCsv(bestCity)
            ));
        }

        Files.write(outputCsv, outLines, StandardCharsets.UTF_8);
    }

    private static String escapeCsv(String value) {
        if (value == null) return "";
        if (value.contains(",") || value.contains("\"") || value.contains("\n")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }
}