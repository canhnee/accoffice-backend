package com.accoffice.ai.rag;

import java.util.*;
import java.util.regex.Pattern;

/** Query-time equivalents only. Never rewrite the stored document or quoted text. */
final class RagEvidence {
    private static final Map<String,String> TERMS = Map.of(
            "mst", "ma so thue", "cccd", "can cuoc cong dan",
            "bhxh", "bao hiem xa hoi", "gtgt", "gia tri gia tang",
            "tncn", "thu nhap ca nhan", "tndn", "thu nhap doanh nghiep");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}]+");
    private static final int LIMIT = 700;

    private RagEvidence() {}

    static String canonical(String folded) {
        String padded = " " + folded + " ";
        for (var entry : TERMS.entrySet()) {
            padded = padded.replace(" " + entry.getValue() + " ", " " + entry.getKey() + " ");
        }
        return padded.strip();
    }

    // Input is the existing list of folded alphanumeric terms, never raw tsquery syntax.
    static String searchTerm(String term) {
        String phrase = TERMS.get(term);
        return phrase == null ? term : "(" + term + " | (" + phrase.replace(" ", " <-> ") + "))";
    }

    private record Hit(int start, int end, String term) {}

    static String excerpt(String raw, List<String> terms) {
        if (raw.length() <= LIMIT) return raw;
        var wanted = new HashSet<>(terms);
        var hits = new ArrayList<Hit>();
        var matcher = WORD.matcher(raw);
        var words = new ArrayList<Hit>();
        while (matcher.find()) {
            String token = AiKnowledgeService.fold(matcher.group());
            words.add(new Hit(matcher.start(), matcher.end(), token));
            if (wanted.contains(token)) hits.add(words.get(words.size()-1));
        }
        for (String term : wanted) {
            if (!TERMS.containsKey(term)) continue;
            String[] phrase = TERMS.get(term).split(" ");
            for (int i = 0; i + phrase.length <= words.size(); i++) {
                int j = 0;
                while (j < phrase.length && words.get(i+j).term().equals(phrase[j])) j++;
                if (j == phrase.length) hits.add(new Hit(words.get(i).start(), words.get(i+j-1).end(), term));
            }
        }
        hits.sort(Comparator.comparingInt(Hit::start));
        // Prefer the shortest span covering the most distinct query terms.
        int width = LIMIT - 2, best = 0, span = width + 1, start = 0;
        for (int i = 0; i < hits.size(); i++) {
            var seen = new HashSet<String>();
            int left = hits.get(i).start();
            for (int j = i; j < hits.size(); j++) {
                Hit hit = hits.get(j);
                int length = hit.end() - left;
                if (length > width) break;
                if (!seen.add(hit.term())) continue;
                if (seen.size() > best || (seen.size() == best && length < span)) {
                    best = seen.size();
                    span = length;
                    start = Math.max(0, Math.min(raw.length() - width, left - (width - length) / 2));
                }
            }
        }
        int end = start + width;
        if (hits.isEmpty()) end = LIMIT - 1;
        if (Character.isLowSurrogate(raw.charAt(start))) start++;
        if (end < raw.length() && Character.isLowSurrogate(raw.charAt(end))) end--;
        return (start > 0 ? "…" : "") + raw.substring(start, end) + (end < raw.length() ? "…" : "");
    }
}
