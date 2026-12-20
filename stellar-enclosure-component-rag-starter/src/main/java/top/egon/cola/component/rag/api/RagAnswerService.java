package top.egon.cola.component.rag.api;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import top.egon.cola.component.rag.common.exception.RagValidationException;

/** Prompt and citation operations over evidence that the host has already authorized. */
public final class RagAnswerService {
    private static final Pattern FOLLOW_UP = Pattern.compile(
            "^(?:那|这|它|该|此|其|前者|后者|上述|上面|还有|为什么|然后|接着|继续|如果|怎么|如何|又|是否|对比一下|再|what about\\b|how about\\b|and\\b)|\\b(?:this|that|these|those|it|they|its|them)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CITATION = Pattern.compile("\\[\\s*([+-]?\\d+)\\s*]");
    private RagAnswerService() {}

    public record Generation(String text, String model, boolean multimodalUsed) {}

    public record AnswerResult(String answer, String outcome, String model,
                               boolean multimodalUsed, List<Integer> citedIndices) {
        public AnswerResult { citedIndices = List.copyOf(citedIndices); }
    }

    /**
     * Fixed answer workflow. The host owns identity, revision checks, media, egress and the model call.
     * A null generation means the host opted into an extractive fallback for an unavailable model.
     * Authorization, cancellation and unclassified failures always propagate.
     */
    public static <T> AnswerResult answer(String instruction, String history, String question, int maxChars,
                                          List<T> sources, Consumer<T> revalidate, Function<T,String> expand,
                                          Function<String,Generation> generate, Supplier<String> fallback) {
        List<T> snapshot = List.copyOf(sources);
        if (snapshot.isEmpty()) return new AnswerResult("", "NO_EVIDENCE", "", false, List.of());
        snapshot.forEach(revalidate);
        List<String> evidence = snapshot.stream().map(expand).toList();
        Generation generated = generate.apply(assemble(instruction, history, evidence, question, maxChars));
        snapshot.forEach(revalidate);
        var citations = citations(generated == null ? null : generated.text(), snapshot.size());
        if (generated == null || citations.invalid() || citations.indices().isEmpty()) {
            String extract = fallback.get();
            var indices = citations(extract, snapshot.size()).indices();
            if (indices.isEmpty()) throw new RagValidationException("Extractive fallback requires a valid source");
            return new AnswerResult(extract, "EXTRACTIVE_FALLBACK", "", false, indices);
        }
        return new AnswerResult(generated.text(), "ANSWERED", generated.model(),
                generated.multimodalUsed(), citations.indices());
    }

    /** Deterministic follow-up expansion. Never use model-generated history as authority. */
    public static String rewrite(String question, List<String> previousQuestions, boolean enabled) {
        if (question == null || question.isBlank()) throw new RagValidationException("Question is required");
        String current = question.strip();
        if (!enabled || previousQuestions == null || !FOLLOW_UP.matcher(current).find()) return current;
        for (int i = previousQuestions.size() - 1; i >= 0 && i >= previousQuestions.size() - 4; i--) {
            String previous = previousQuestions.get(i);
            if (previous != null && !previous.isBlank() && !previous.strip().equals(current)) {
                return current + " " + prefix(previous.strip(), 256);
            }
        }
        return current;
    }

    /** Keep instructions, original question and stable source numbers even under truncation. */
    public static String assemble(String instruction, String history, List<String> evidence,
                                  String question, int maxChars) {
        if (instruction == null || question == null || question.isBlank() || evidence == null || evidence.isEmpty()) {
            throw new RagValidationException("Instructions, question and authorized evidence are required");
        }
        String heading = instruction + "\n\n";
        String context = history == null || history.isBlank() ? "" : "【近期问题】\n" + history.strip() + "\n\n";
        String sources = "【已授权检索证据】\n";
        String end = "【用户问题】\n" + question;
        if (maxChars < 1) throw new RagValidationException("Invalid prompt budget");
        int available = maxChars - heading.length() - sources.length() - end.length();
        if (available < 0 || available / evidence.size() < 12) {
            throw new RagValidationException("Prompt has insufficient space for the question and evidence");
        }
        context = prefix(context, Math.min(available / 6, available - 12 * evidence.size()));
        StringBuilder output = new StringBuilder(heading).append(context).append(sources);
        for (int i = 0; i < evidence.size(); i++) {
            String source = evidence.get(i);
            if (source == null || source.isBlank()) throw new RagValidationException("Missing evidence");
            int budget = (maxChars - output.length() - end.length()) / (evidence.size() - i);
            String label = "[" + (i + 1) + "] ";
            output.append(label).append(prefix(source, budget - label.length() - 2)).append("\n\n");
        }
        return output.append(end).toString();
    }

    private static String prefix(String text, int limit) {
        if (text.length() <= limit) return text;
        if (limit <= 0) return "";
        return text.substring(0, Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit);
    }

    public static List<Integer> citedIndices(String answer, int evidenceCount) {
        return citations(answer, evidenceCount).indices();
    }

    public static boolean hasInvalidCitations(String answer, int evidenceCount) {
        return citations(answer, evidenceCount).invalid();
    }

    private static CitationResult citations(String answer, int count) {
        var matcher = CITATION.matcher(answer == null ? "" : answer);
        Set<Integer> indices = new LinkedHashSet<>();
        boolean invalid = false;
        while (matcher.find()) {
            try {
                int index = Integer.parseInt(matcher.group(1));
                if (index < 1 || index > count) invalid = true;
                else indices.add(index - 1);
            } catch (NumberFormatException overflow) {
                invalid = true;
            }
        }
        return new CitationResult(List.copyOf(indices), invalid);
    }

    private record CitationResult(List<Integer> indices, boolean invalid) {}
}
