package top.egon.cola.component.rag.chunk;

import top.egon.cola.component.rag.common.exception.RagValidationException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Enterprise format-aware document chunker with Contextual Chunk Header synthesis:
 * <ul>
 *   <li>{@code AUTO}: selects {@code QA_PAIR} for QA entries, {@code EXCEL_TABLE} for spreadsheet/table segments,
 *       {@code MARKDOWN_HEADING} for Markdown/heading documents, and Chinese-aware {@code RECURSIVE} for PDF/Office/Text.</li>
 *   <li>{@code IMAGE} segments remain atomic multimodal chunks linked to their {@code assetIndex} and {@code pageNo}.</li>
 *   <li>{@code TABLE} segments split on row boundaries and repeat the Markdown table header in every chunk.</li>
 *   <li>{@code Contextual Header}: prepends {@code [知识库 | 目录 | 文档 | 章节 | 页码]} to the text fed into embedding and FTS.</li>
 * </ul>
 */
public class SmartFormatChunker {

    private static final Pattern MD_HEADING = Pattern.compile("^(#{1,6})\\s+(.+)$");
    private static final List<String> RECURSIVE_SEPARATORS = List.of(
            "\n\n", "\n", "。", "！", "？", "；", ". ", "! ", "? ", "; ", "，", ", ", " "
    );
    private static final int MAX_CHUNKS_PER_REVISION = 9_999;

    public record InputSegment(
            String modality,     // TEXT | TABLE | IMAGE
            String text,
            Integer pageNo,
            String headingPath,
            Integer assetIndex
    ) {}

    public record ChunkingOptions(
            String strategy,     // AUTO | MARKDOWN_HEADING | RECURSIVE | EXCEL_TABLE | QA_PAIR | TOKEN
            int chunkSize,       // target character budget (default 800, range 128..4000)
            int chunkOverlap     // character overlap (default 120, range 0..1000)
    ) {
        public ChunkingOptions {
            strategy = normalizeStrategy(strategy);
            if (chunkSize < 1 || chunkSize > 4000 || chunkOverlap < 0 || chunkOverlap >= chunkSize) {
                throw new RagValidationException("Invalid chunk size or overlap");
            }
        }

        public static ChunkingOptions normalized(String strategy, Integer size, Integer overlap) {
            String strat = normalizeStrategy(strategy);
            int s = size == null ? 800 : Math.max(128, Math.min(4000, size));
            int o = overlap == null ? 120 : Math.max(0, Math.min(s / 2, overlap));
            return new ChunkingOptions(strat, s, o);
        }
    }

    public record ContextMeta(
            String kbName,
            String folderPath,
            String categoryName,
            String docTitle,
            String sourceType,
            String fileName,
            List<String> tags
    ) {
        public ContextMeta {
            tags = tags == null ? List.of() : List.copyOf(tags);
        }
    }

    public record ProducedChunk(
            int chunkIndex,
            String modality,         // TEXT | TABLE | IMAGE
            String content,          // Clean display & citation text
            String contextualText,   // Contextualized text used for dense embedding
            String contentHash,      // SHA-256 of clean content
            Integer pageNo,
            String headingPath,
            Integer assetIndex
    ) {}

    public static String normalizeStrategy(String raw) {
        if (raw == null || raw.isBlank()) {
            return "AUTO";
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "MARKDOWN_HEADING", "RECURSIVE", "EXCEL_TABLE", "QA_PAIR", "TOKEN" -> raw.trim().toUpperCase(Locale.ROOT);
            default -> "AUTO";
        };
    }

    public List<ProducedChunk> chunkDocument(
            List<InputSegment> segments,
            ChunkingOptions options,
            ContextMeta meta) {
        if (segments == null || segments.isEmpty()) {
            return List.of();
        }
        ChunkingOptions opts = options == null ? ChunkingOptions.normalized("AUTO", 800, 120) : options;
        String effectiveStrategy = resolveEffectiveStrategy(opts.strategy(), meta);

        List<RawPiece> pieces = new ArrayList<>();
        for (InputSegment seg : segments) {
            if (seg == null || seg.text() == null || seg.text().isBlank()) {
                continue;
            }
            String modality = seg.modality() == null ? "TEXT" : seg.modality().toUpperCase(Locale.ROOT);
            if ("IMAGE".equals(modality)) {
                pieces.add(new RawPiece("IMAGE", seg.text().trim(), seg.pageNo(), seg.headingPath(), seg.assetIndex()));
                continue;
            }
            if ("TABLE".equals(modality) || "EXCEL_TABLE".equals(effectiveStrategy)) {
                pieces.addAll(splitMarkdownTablePreservingHeader(seg.text(), opts.chunkSize(), seg.pageNo(), seg.headingPath()));
                continue;
            }
            if ("QA_PAIR".equals(effectiveStrategy)) {
                pieces.addAll(splitQaPairAtomically(seg.text(), opts.chunkSize(), meta == null ? null : meta.docTitle()));
                continue;
            }
            if ("MARKDOWN_HEADING".equals(effectiveStrategy)) {
                pieces.addAll(splitMarkdownByHeadings(seg.text(), opts.chunkSize(), opts.chunkOverlap(), seg.pageNo(), seg.headingPath()));
                continue;
            }
            if ("TOKEN".equals(effectiveStrategy)) {
                pieces.addAll(splitFixedWindow(seg.text(), opts.chunkSize(), opts.chunkOverlap(), seg.pageNo(), seg.headingPath()));
                continue;
            }
            pieces.addAll(splitRecursiveChineseAware(seg.text(), opts.chunkSize(), opts.chunkOverlap(), seg.pageNo(), seg.headingPath()));
        }

        if (pieces.size() > MAX_CHUNKS_PER_REVISION) {
            throw new RagValidationException("Too many chunks for one document revision");
        }
        List<ProducedChunk> result = new ArrayList<>(pieces.size());
        for (RawPiece p : pieces) {
            String clean = p.text().trim();
            if (clean.isEmpty()) {
                continue;
            }
            String contextual = buildContextualText(meta, p.modality(), p.headingPath(), p.pageNo(), clean);
            result.add(new ProducedChunk(
                    result.size(),
                    p.modality(),
                    clean,
                    contextual,
                    sha256Hex(clean),
                    p.pageNo(),
                    p.headingPath() == null ? "" : p.headingPath(),
                    p.assetIndex()
            ));
        }
        return List.copyOf(result);
    }

    private static String resolveEffectiveStrategy(String configured, ContextMeta meta) {
        if (!"AUTO".equals(configured)) {
            return configured;
        }
        if (meta != null) {
            if ("QA_PAIR".equalsIgnoreCase(meta.sourceType())) {
                return "QA_PAIR";
            }
            String fn = meta.fileName() == null ? "" : meta.fileName().toLowerCase(Locale.ROOT);
            if (fn.endsWith(".xlsx") || fn.endsWith(".xls") || fn.endsWith(".csv")) {
                return "EXCEL_TABLE";
            }
            if (fn.endsWith(".md") || fn.endsWith(".markdown") || "TEXT".equalsIgnoreCase(meta.sourceType())) {
                return "MARKDOWN_HEADING";
            }
        }
        return "RECURSIVE";
    }

    /**
     * Splits Markdown tables on row boundaries and repeats the table header + separator row in every batch.
     */
    private static List<RawPiece> splitMarkdownTablePreservingHeader(
            String text, int budget, Integer pageNo, String baseHeading) {
        String[] lines = text.split("\n");
        String titleBanner = "";
        int tableHeaderIdx = -1;
        for (int i = 0; i < lines.length - 1; i++) {
            String line = lines[i].trim();
            String next = lines[i + 1].trim();
            if (line.startsWith("#") && titleBanner.isEmpty()) {
                titleBanner = line;
            }
            if (line.startsWith("|") && next.startsWith("|") && next.contains("---")) {
                tableHeaderIdx = i;
                break;
            }
        }
        if (tableHeaderIdx < 0) {
            return splitRecursiveChineseAware(text, budget, Math.min(100, budget / 6), pageNo, baseHeading);
        }
        String headerPrefix = (titleBanner.isEmpty() ? "" : titleBanner + "\n")
                + lines[tableHeaderIdx] + "\n" + lines[tableHeaderIdx + 1] + "\n";
        int effectiveBudget = Math.max(budget, headerPrefix.length() + 240);

        List<RawPiece> out = new ArrayList<>();
        StringBuilder current = new StringBuilder(headerPrefix);
        int rowsInBatch = 0;
        for (int i = tableHeaderIdx + 2; i < lines.length; i++) {
            String row = lines[i];
            if (row.isBlank()) {
                continue;
            }
            if (rowsInBatch > 0 && (current.length() + row.length() + 1 > effectiveBudget || rowsInBatch >= 30)) {
                out.add(new RawPiece("TABLE", current.toString().trim(), pageNo, baseHeading, null));
                current.setLength(0);
                current.append(headerPrefix);
                rowsInBatch = 0;
            }
            current.append(row).append('\n');
            rowsInBatch++;
        }
        if (rowsInBatch > 0 || out.isEmpty()) {
            out.add(new RawPiece("TABLE", current.toString().trim(), pageNo, baseHeading, null));
        }
        return out;
    }

    /**
     * Keeps QA_PAIR atomic unless the answer exceeds 3x chunk budget, in which case each split retains the question header.
     */
    private static List<RawPiece> splitQaPairAtomically(String text, int budget, String fallbackTitle) {
        if (text.length() <= Math.max(1600, budget * 3)) {
            return List.of(new RawPiece("TEXT", text.trim(), null, fallbackTitle, null));
        }
        int ansIdx = text.indexOf("## 标准答案");
        if (ansIdx <= 0) {
            return splitRecursiveChineseAware(text, budget * 2, 120, null, fallbackTitle);
        }
        String questionHeader = text.substring(0, ansIdx).trim() + "\n\n## 标准答案\n";
        String answerBody = text.substring(ansIdx + "## 标准答案".length()).trim();
        List<RawPiece> sub = splitRecursiveChineseAware(answerBody, Math.max(budget, 800), 100, null, fallbackTitle);
        List<RawPiece> out = new ArrayList<>(sub.size());
        for (RawPiece p : sub) {
            out.add(new RawPiece("TEXT", questionHeader + p.text(), null, fallbackTitle, null));
        }
        return out;
    }

    private static List<RawPiece> splitMarkdownByHeadings(
            String text, int budget, int overlap, Integer pageNo, String inheritedHeading) {
        Deque<HeadingNode> stack = new ArrayDeque<>();
        StringBuilder sectionBuf = new StringBuilder();
        String currentPath = inheritedHeading == null ? "" : inheritedHeading;
        List<RawPiece> out = new ArrayList<>();

        for (String line : text.split("\n", -1)) {
            Matcher m = MD_HEADING.matcher(line.trim());
            if (m.matches()) {
                flushMarkdownSection(sectionBuf, budget, overlap, pageNo, currentPath, out);
                int level = m.group(1).length();
                String hTitle = m.group(2).trim();
                while (!stack.isEmpty() && stack.peek().level() >= level) {
                    stack.pop();
                }
                stack.push(new HeadingNode(level, hTitle));
                currentPath = buildHeadingPath(stack, inheritedHeading);
            }
            sectionBuf.append(line).append('\n');
        }
        flushMarkdownSection(sectionBuf, budget, overlap, pageNo, currentPath, out);
        return out;
    }

    private static void flushMarkdownSection(
            StringBuilder buf, int budget, int overlap, Integer pageNo, String headingPath, List<RawPiece> out) {
        String content = buf.toString().trim();
        buf.setLength(0);
        if (content.isEmpty()) {
            return;
        }
        if (content.length() <= budget) {
            out.add(new RawPiece("TEXT", content, pageNo, headingPath, null));
        } else {
            out.addAll(splitRecursiveChineseAware(content, budget, overlap, pageNo, headingPath));
        }
    }

    private static String buildHeadingPath(Deque<HeadingNode> stack, String inherited) {
        List<String> names = new ArrayList<>();
        for (HeadingNode n : stack) {
            names.add(n.title());
        }
        Collections.reverse(names);
        String joined = String.join(" > ", names);
        if (inherited != null && !inherited.isBlank() && !joined.startsWith(inherited)) {
            return inherited + " > " + joined;
        }
        return joined;
    }

    private static List<RawPiece> splitRecursiveChineseAware(
            String text, int budget, int overlap, Integer pageNo, String headingPath) {
        List<String> raw = new ArrayList<>();
        recursiveSplit(text.trim(), 0, budget, raw);
        List<String> overlapped = applyCharOverlap(raw, budget, overlap);
        List<RawPiece> out = new ArrayList<>(overlapped.size());
        for (String s : overlapped) {
            if (!s.isBlank()) {
                out.add(new RawPiece("TEXT", s.trim(), pageNo, headingPath, null));
            }
        }
        return out;
    }

    private static void recursiveSplit(String text, int sepIdx, int budget, List<String> out) {
        if (text == null || text.isBlank()) {
            return;
        }
        if (text.length() <= budget) {
            out.add(text);
            return;
        }
        if (sepIdx >= RECURSIVE_SEPARATORS.size()) {
            for (int start = 0; start < text.length(); start += budget) {
                out.add(text.substring(start, Math.min(text.length(), start + budget)));
            }
            return;
        }
        String sep = RECURSIVE_SEPARATORS.get(sepIdx);
        String[] parts = text.split(Pattern.quote(sep), -1);
        if (parts.length <= 1) {
            recursiveSplit(text, sepIdx + 1, budget, out);
            return;
        }
        StringBuilder buf = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            String candidate = parts[i] + (i < parts.length - 1 ? sep : "");
            if (buf.length() > 0 && buf.length() + candidate.length() > budget) {
                recursiveSplit(buf.toString(), sepIdx + 1, budget, out);
                buf.setLength(0);
            }
            buf.append(candidate);
        }
        if (buf.length() > 0) {
            recursiveSplit(buf.toString(), sepIdx + 1, budget, out);
        }
    }

    private static List<RawPiece> splitFixedWindow(
            String text, int budget, int overlap, Integer pageNo, String headingPath) {
        List<RawPiece> out = new ArrayList<>();
        String clean = text.trim();
        int step = Math.max(32, budget - overlap);
        for (int start = 0; start < clean.length(); start += step) {
            int end = Math.min(clean.length(), start + budget);
            String sub = clean.substring(start, end).trim();
            if (!sub.isEmpty()) {
                out.add(new RawPiece("TEXT", sub, pageNo, headingPath, null));
            }
            if (end >= clean.length()) {
                break;
            }
        }
        return out;
    }

    private static List<String> applyCharOverlap(List<String> pieces, int budget, int overlap) {
        if (overlap <= 0 || pieces.size() <= 1) {
            return pieces;
        }
        List<String> result = new ArrayList<>(pieces.size());
        String prev = "";
        for (String p : pieces) {
            String trimmed = p.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (!prev.isEmpty()) {
                int take = Math.min(overlap, prev.length());
                String prefix = prev.substring(prev.length() - take).trim();
                if (!prefix.isEmpty() && prefix.length() + 1 + trimmed.length() <= budget + overlap) {
                    result.add(prefix + "\n" + trimmed);
                } else {
                    result.add(trimmed);
                }
            } else {
                result.add(trimmed);
            }
            prev = trimmed;
        }
        return result;
    }

    private static String buildContextualText(
            ContextMeta meta, String modality, String headingPath, Integer pageNo, String content) {
        StringBuilder sb = new StringBuilder("[");
        if (meta != null) {
            if (meta.kbName() != null && !meta.kbName().isBlank()) {
                sb.append("知识库: ").append(meta.kbName());
            }
            if (meta.folderPath() != null && !meta.folderPath().isBlank()) {
                sb.append(" | 目录: ").append(meta.folderPath());
            }
            if (meta.categoryName() != null && !meta.categoryName().isBlank()) {
                sb.append(" | 分类: ").append(meta.categoryName());
            }
            if (meta.docTitle() != null && !meta.docTitle().isBlank()) {
                sb.append(" | 文档: ").append(meta.docTitle());
            }
            if (meta.tags() != null && !meta.tags().isEmpty()) {
                sb.append(" | 标签: ").append(String.join(",", meta.tags()));
            }
        }
        if (headingPath != null && !headingPath.isBlank()) {
            sb.append(" | 章节: ").append(headingPath);
        }
        if (pageNo != null && pageNo > 0) {
            sb.append(" | 页码: 第").append(pageNo).append("页");
        }
        if ("IMAGE".equals(modality)) {
            sb.append(" | 模态: 图片");
        } else if ("TABLE".equals(modality)) {
            sb.append(" | 模态: 表格");
        }
        sb.append("]\n").append(content);
        return sb.toString();
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record HeadingNode(int level, String title) {}

    private record RawPiece(String modality, String text, Integer pageNo, String headingPath, Integer assetIndex) {}
}
