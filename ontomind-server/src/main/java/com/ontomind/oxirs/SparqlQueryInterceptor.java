package com.ontomind.oxirs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Intercepts SPARQL queries to separate triple patterns into:
 * - directPatterns: can be answered from TDB2 (base + FC-inferred)
 * - bcPatterns: require backward chaining via OxiRS BC engine
 */
public class SparqlQueryInterceptor {

    private static final Logger log = LoggerFactory.getLogger(SparqlQueryInterceptor.class);

    // Matches triple patterns in SPARQL WHERE clauses: ?s ?p ?o or <iri> ?p ?o etc.
    // Handles optional { ... } and nested patterns.
    // PNAME allows an empty prefix (default prefix form ":local") in addition to "p:local".
    private static final String VAR = "[?$]\\w+";
    private static final String IRI_REF = "<[^>]*>";
    private static final String PNAME = "[\\w.-]*:[\\w.-]+";
    private static final String SUBJECT = "(" + VAR + "|\\{[^}]*\\}|" + IRI_REF + "|" + PNAME + ")";
    private static final String PREDICATE = "(" + VAR + "|" + IRI_REF + "|" + PNAME + "|a)";
    private static final String OBJECT = "(" + VAR + "|" + IRI_REF + "|" + PNAME
            + "|\"[^\"]*\"(?:@\\w+|\\^\\^<[^>]*>)?|\\d+(?:\\.\\d+)?)";
    private static final Pattern TRIPLE_PATTERN = Pattern.compile(
            SUBJECT + "\\s+" + PREDICATE + "\\s+" + OBJECT);

    // PREFIX <pname>: <iri> — pname may be empty for the default prefix ("PREFIX : <...>").
    private static final Pattern PREFIX_PATTERN = Pattern.compile(
            "PREFIX\\s+([\\w.-]*)\\s*:\\s*<([^>]*)>", Pattern.CASE_INSENSITIVE);

    private static final String RDF_TYPE_IRI = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";

    private static final Pattern FILTER_PATTERN = Pattern.compile(
            "FILTER\\s*\\([^)]*\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern OPTIONAL_PATTERN = Pattern.compile(
            "OPTIONAL\\s*\\{[^}]*\\}", Pattern.CASE_INSENSITIVE);

    private final Set<String> bcPredicates = new HashSet<>();

    public void setBcPredicates(Set<String> predicates) {
        bcPredicates.clear();
        for (String p : predicates) {
            bcPredicates.add(normalizeIri(p));
        }
    }

    public void addBcPredicate(String predicateUri) {
        bcPredicates.add(normalizeIri(predicateUri));
    }

    public boolean hasBcPredicates() {
        return !bcPredicates.isEmpty();
    }

    /**
     * Analyzes a SPARQL query and returns the interception result.
     */
    public InterceptionResult analyze(String sparql) {
        // Extract WHERE clause
        String whereClause = extractWhereClause(sparql);
        if (whereClause == null || whereClause.isBlank()) {
            return InterceptionResult.directOnly(sparql);
        }

        // Extract triple patterns (prefix declarations resolved for predicate normalization)
        Map<String, String> prefixes = parsePrefixes(sparql);
        List<TriplePattern> allPatterns = extractTriplePatterns(whereClause, prefixes);

        // Separate into direct and BC patterns
        List<TriplePattern> bcPatterns = new ArrayList<>();
        List<TriplePattern> directPatterns = new ArrayList<>();

        for (TriplePattern pattern : allPatterns) {
            if (isBcPattern(pattern)) {
                bcPatterns.add(pattern);
            } else {
                directPatterns.add(pattern);
            }
        }

        if (bcPatterns.isEmpty()) {
            return InterceptionResult.directOnly(sparql);
        }

        // Build a modified SPARQL with only direct patterns for TDB2
        String directSparql = buildDirectSparql(sparql, directPatterns);

        log.debug("[SparqlInterceptor] Patterns: {} total, {} BC, {} direct",
                allPatterns.size(), bcPatterns.size(), directPatterns.size());

        return new InterceptionResult(directSparql, bcPatterns, directPatterns, sparql);
    }

    private boolean isBcPattern(TriplePattern pattern) {
        String predicate = pattern.getPredicate();
        if (predicate == null) return false;
        // Predicate is already normalized to a bare IRI during extraction,
        // and bcPredicates stores bare IRIs, so a direct containment check is sufficient.
        return bcPredicates.contains(predicate);
    }

    private String extractWhereClause(String sparql) {
        Pattern wherePattern = Pattern.compile(
                "WHERE\\s*\\{", Pattern.CASE_INSENSITIVE);
        Matcher m = wherePattern.matcher(sparql);
        if (!m.find()) {
            // Try to find SELECT ... { pattern without WHERE keyword
            Pattern selectPattern = Pattern.compile(
                    "SELECT\\s+[^{]*\\{", Pattern.CASE_INSENSITIVE);
            Matcher sm = selectPattern.matcher(sparql);
            if (sm.find()) {
                int openBrace = sm.end() - 1;
                int closeBrace = findMatchingBrace(sparql, openBrace);
                if (closeBrace > openBrace) {
                    return sparql.substring(openBrace, closeBrace + 1);
                }
            }
            return null;
        }
        int openBrace = m.end() - 1;
        int closeBrace = findMatchingBrace(sparql, openBrace);
        if (closeBrace > openBrace) {
            return sparql.substring(openBrace, closeBrace + 1);
        }
        return null;
    }

    private int findMatchingBrace(String s, int openPos) {
        int depth = 0;
        for (int i = openPos; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private List<TriplePattern> extractTriplePatterns(String whereClause, Map<String, String> prefixes) {
        List<TriplePattern> patterns = new ArrayList<>();
        // Remove FILTER and OPTIONAL blocks for cleaner pattern matching
        String cleaned = FILTER_PATTERN.matcher(whereClause).replaceAll("");
        cleaned = OPTIONAL_PATTERN.matcher(cleaned).replaceAll("");

        Matcher m = TRIPLE_PATTERN.matcher(cleaned);
        while (m.find()) {
            String subject = m.group(1);
            String predicate = normalizePredicate(m.group(2), prefixes);
            String object = m.group(3);

            TriplePattern tp = new TriplePattern(subject, predicate, object);
            patterns.add(tp);
        }
        return patterns;
    }

    /**
     * Parses PREFIX declarations (including the default prefix {@code PREFIX : <...>})
     * into a prefix-name → namespace-iri map.
     */
    private Map<String, String> parsePrefixes(String sparql) {
        Map<String, String> prefixes = new LinkedHashMap<>();
        Matcher m = PREFIX_PATTERN.matcher(sparql);
        while (m.find()) {
            prefixes.put(m.group(1), m.group(2));
        }
        return prefixes;
    }

    /**
     * Normalizes a predicate token to a bare IRI so it can be compared against
     * {@link #bcPredicates} (whose keys are bare head-predicate IRIs):
     * <ul>
     *   <li>{@code <iri>} → {@code iri}</li>
     *   <li>{@code :local} / {@code p:local} → expanded via PREFIX declarations</li>
     *   <li>{@code a} → {@code rdf:type} IRI</li>
     * </ul>
     * Variables and unresolved prefixed names are returned unchanged.
     */
    private String normalizePredicate(String predicate, Map<String, String> prefixes) {
        if (predicate == null) return null;
        predicate = predicate.trim();
        if ("a".equals(predicate)) {
            return RDF_TYPE_IRI;
        }
        if (predicate.startsWith("<") && predicate.endsWith(">")) {
            return predicate.substring(1, predicate.length() - 1);
        }
        int colon = predicate.indexOf(':');
        if (colon >= 0) {
            String prefix = predicate.substring(0, colon);
            String base = prefixes.get(prefix);
            if (base != null) {
                return base + predicate.substring(colon + 1);
            }
            // Unknown prefix: leave as-is (cannot resolve without its declaration).
        }
        return predicate;
    }

    /**
     * Strips surrounding angle brackets from an IRI reference, so stored BC keys stay bare.
     */
    private static String normalizeIri(String iri) {
        if (iri != null && iri.startsWith("<") && iri.endsWith(">")) {
            return iri.substring(1, iri.length() - 1);
        }
        return iri;
    }

    private String buildDirectSparql(String originalSparql, List<TriplePattern> directPatterns) {
        if (directPatterns.isEmpty()) {
            // All patterns are BC — return a query that returns no results from TDB2
            return originalSparql.replaceFirst(
                    "WHERE\\s*\\{[^}]*\\}",
                    "WHERE { VALUES ?x { } }");
        }
        // For simplicity, return the original query — TDB2 may still have some results
        // In a full implementation, we'd rewrite the query to remove BC patterns
        return originalSparql;
    }

    // ============================================================
    // Data types
    // ============================================================

    public static class TriplePattern {
        private final String subject;
        private final String predicate;
        private final String object;

        public TriplePattern(String subject, String predicate, String object) {
            this.subject = subject;
            this.predicate = predicate;
            this.object = object;
        }

        public String getSubject() { return subject; }
        public String getPredicate() { return predicate; }
        public String getObject() { return object; }

        @Override
        public String toString() {
            return subject + " " + predicate + " " + object + " .";
        }
    }

    public static class InterceptionResult {
        private final String directSparql;
        private final List<TriplePattern> bcPatterns;
        private final List<TriplePattern> directPatterns;
        private final String originalSparql;
        private final boolean hasBc;

        public InterceptionResult(String directSparql, List<TriplePattern> bcPatterns,
                                   List<TriplePattern> directPatterns, String originalSparql) {
            this.directSparql = directSparql;
            this.bcPatterns = bcPatterns;
            this.directPatterns = directPatterns;
            this.originalSparql = originalSparql;
            this.hasBc = !bcPatterns.isEmpty();
        }

        public static InterceptionResult directOnly(String sparql) {
            return new InterceptionResult(sparql, List.of(), List.of(), sparql);
        }

        public String getDirectSparql() { return directSparql; }
        public List<TriplePattern> getBcPatterns() { return bcPatterns; }
        public List<TriplePattern> getDirectPatterns() { return directPatterns; }
        public String getOriginalSparql() { return originalSparql; }
        public boolean hasBc() { return hasBc; }
    }
}
