package top.egon.cola.component.rag.multimodal;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFPictureData;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTableCell;
import org.apache.poi.xslf.usermodel.XSLFTableRow;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xssf.usermodel.XSSFPictureData;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFPicture;
import org.apache.poi.xwpf.usermodel.XWPFPictureData;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import top.egon.cola.component.common.core.exception.CommonException;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * CPU-friendly multimodal document parser supporting:
 * <ul>
 *   <li>Standalone images ({@code .png}, {@code .jpg}, {@code .jpeg}, {@code .webp})</li>
 *   <li>PDF ({@code PDFBox 3.0}): per-page text + embedded images (deduped, icon-filtered) + 150 DPI CPU page render fallback for scanned/diagram pages</li>
 *   <li>Word ({@code .docx}): paragraphs with heading hierarchy, Markdown tables, and inline embedded pictures</li>
 *   <li>PowerPoint ({@code .pptx}): per-slide title, text shapes, speaker notes, Markdown tables, and slide pictures</li>
 *   <li>Excel / CSV ({@code .xlsx}, {@code .csv}): header-preserving Markdown tables per sheet + embedded pictures</li>
 *   <li>Markdown / Text / QA ({@code .md}, {@code .txt})</li>
 * </ul>
 */
@Slf4j
@RequiredArgsConstructor
public class MultimodalDocumentParser {

    private final int minEmbeddedImagePx;
    private final int maxPdfRenderedPages;

    public record ExtractedAsset(
            int assetIndex,
            String assetKind,       // STANDALONE_IMAGE | PDF_EMBEDDED | PDF_PAGE_RENDER | OFFICE_EMBEDDED
            String fileName,
            String mimeType,
            String extension,
            byte[] bytes,
            Integer width,
            Integer height,
            Integer pageNo,
            String sha256,
            String surroundingCaption
    ) {
        public ExtractedAsset { bytes = bytes.clone(); }
        @Override public byte[] bytes() { return bytes.clone(); }
    }

    public record ExtractedTextBlock(
            String modality,        // TEXT | TABLE
            String text,
            Integer pageNo,
            String headingPath
    ) {}

    public record ParseOutcome(
            String fullExtractedText,
            List<ExtractedTextBlock> textBlocks,
            List<ExtractedAsset> assets
    ) {
        public ParseOutcome {
            textBlocks = List.copyOf(textBlocks);
            assets = List.copyOf(assets);
        }
    }

    public record ImageDimensions(int width, int height) {}

    public static boolean isImageMediaOrExtension(String fileName, String mediaType) {
        String mt = mediaType == null ? "" : mediaType.toLowerCase(Locale.ROOT);
        if (mt.startsWith("image/")) {
            return true;
        }
        String ext = extensionOf(fileName);
        return Set.of("png", "jpg", "jpeg", "webp", "gif").contains(ext);
    }

    public static String resolveCanonicalMediaType(String fileName, String declaredMediaType) {
        String ext = extensionOf(fileName);
        return switch (ext) {
            case "md", "markdown" -> "text/markdown";
            case "txt" -> "text/plain";
            case "csv" -> "text/csv";
            case "pdf" -> "application/pdf";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "webp" -> "image/webp";
            case "gif" -> "image/gif";
            default -> {
                String mt = declaredMediaType == null ? "" : declaredMediaType.trim().toLowerCase(Locale.ROOT);
                if (mt.startsWith("text/") || mt.startsWith("image/") || "application/pdf".equals(mt)
                        || mt.contains("officedocument")) {
                    yield mt;
                }
                throw new CommonException(415, "KNOWLEDGE_MEDIA_UNSUPPORTED",
                        "不支持的文件格式: " + (fileName == null ? mt : fileName)
                                + "（支持 PDF、DOCX、PPTX、XLSX、CSV、MD、TXT、PNG、JPG、WEBP、GIF）");
            }
        };
    }

    public ParseOutcome parse(String fileName, String mediaType, byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            throw new CommonException(422, "KNOWLEDGE_VALIDATION_FAILED", "上传文件内容为空");
        }
        String canonical = resolveCanonicalMediaType(fileName, mediaType);
        String ext = extensionOf(fileName);
        if (canonical.startsWith("image/")) {
            return parseStandaloneImage(fileName, canonical, ext, rawBytes);
        }
        if ("application/pdf".equals(canonical) || "pdf".equals(ext)) {
            return parsePdf(fileName, rawBytes);
        }
        if (canonical.contains("wordprocessingml") || "docx".equals(ext)) {
            return parseDocx(fileName, rawBytes);
        }
        if (canonical.contains("presentationml") || "pptx".equals(ext)) {
            return parsePptx(fileName, rawBytes);
        }
        if (canonical.contains("spreadsheetml") || "xlsx".equals(ext)) {
            return parseXlsx(fileName, rawBytes);
        }
        if ("text/csv".equals(canonical) || "csv".equals(ext)) {
            return parseCsv(fileName, rawBytes);
        }
        return parsePlainOrMarkdown(rawBytes);
    }

    private ParseOutcome parseStandaloneImage(String fileName, String mimeType, String ext, byte[] rawBytes) {
        ImageDimensions dims = inspectDimensions(rawBytes, mimeType);
        String safeExt = ext.isEmpty() ? mimeToExt(mimeType) : ext;
        String safeName = (fileName == null || fileName.isBlank()) ? ("image." + safeExt) : fileName;
        ExtractedAsset asset = new ExtractedAsset(
                0,
                "STANDALONE_IMAGE",
                safeName,
                mimeType,
                safeExt,
                rawBytes,
                dims == null ? null : dims.width(),
                dims == null ? null : dims.height(),
                1,
                sha256Hex(rawBytes),
                safeName
        );
        return new ParseOutcome("[图片资产: " + safeName + "]", List.of(), List.of(asset));
    }

    private ParseOutcome parsePdf(String fileName, byte[] rawBytes) {
        List<ExtractedTextBlock> textBlocks = new ArrayList<>();
        List<ExtractedAsset> assets = new ArrayList<>();
        Set<String> seenImageHashes = new HashSet<>();
        StringBuilder allText = new StringBuilder();
        int minPx = Math.max(32, minEmbeddedImagePx);
        int maxRenderPages = Math.max(0, maxPdfRenderedPages);
        int renderedPages = 0;

        try (PDDocument doc = Loader.loadPDF(rawBytes)) {
            int totalPages = doc.getNumberOfPages();
            PDFTextStripper stripper = new PDFTextStripper();
            PDFRenderer renderer = new PDFRenderer(doc);

            for (int pageNo = 1; pageNo <= totalPages; pageNo++) {
                stripper.setStartPage(pageNo);
                stripper.setEndPage(pageNo);
                String pageText = stripper.getText(doc);
                String trimmedPage = pageText == null ? "" : pageText.trim();
                String captionSnippet = snippet(trimmedPage, 360);

                if (!trimmedPage.isEmpty()) {
                    textBlocks.add(new ExtractedTextBlock("TEXT", trimmedPage, pageNo, "第" + pageNo + "页"));
                    allText.append(trimmedPage).append("\n\n");
                }

                PDPage pdPage = doc.getPage(pageNo - 1);
                int beforePageAssets = assets.size();
                extractPdfResourcesImages(
                        pdPage.getResources(), 0, pageNo, minPx, captionSnippet, fileName, seenImageHashes, assets);
                boolean extractedEmbeddedOnPage = assets.size() > beforePageAssets;

                // Scanned page or pure vector diagram page fallback: rasterize at 150 DPI on CPU
                int nonWsChars = trimmedPage.replaceAll("\\s+", "").length();
                if (nonWsChars < 30 && !extractedEmbeddedOnPage && renderedPages < maxRenderPages) {
                    try {
                        BufferedImage rendered = renderer.renderImageWithDPI(pageNo - 1, 150f, ImageType.RGB);
                        byte[] pngBytes = encodePng(rendered);
                        String hash = sha256Hex(pngBytes);
                        if (pngBytes.length > 0 && seenImageHashes.add(hash)) {
                            assets.add(new ExtractedAsset(
                                    assets.size(),
                                    "PDF_PAGE_RENDER",
                                    baseName(fileName) + "-page-" + pageNo + ".png",
                                    "image/png",
                                    "png",
                                    pngBytes,
                                    rendered.getWidth(),
                                    rendered.getHeight(),
                                    pageNo,
                                    hash,
                                    captionSnippet.isEmpty() ? (baseName(fileName) + " 第" + pageNo + "页扫描/图表页") : captionSnippet
                            ));
                            renderedPages++;
                        }
                    } catch (Exception renderEx) {
                        log.debug("Skipped 150-DPI PDF page render page={} failure={}",
                                pageNo, renderEx.getClass().getSimpleName());
                    }
                }
            }
        } catch (IOException ex) {
            throw new CommonException(422, "KNOWLEDGE_VALIDATION_FAILED", "PDF 解析失败，请确认文件未损坏且未加密");
        }
        return new ParseOutcome(allText.toString().trim(), textBlocks, assets);
    }

    private void extractPdfResourcesImages(
            PDResources resources,
            int depth,
            int pageNo,
            int minPx,
            String captionSnippet,
            String docFileName,
            Set<String> seenHashes,
            List<ExtractedAsset> assets) {
        if (resources == null || depth > 2 || assets.size() >= 120) {
            return;
        }
        for (COSName name : resources.getXObjectNames()) {
            try {
                PDXObject xObj = resources.getXObject(name);
                if (xObj instanceof PDImageXObject imgObj) {
                    int w = imgObj.getWidth();
                    int h = imgObj.getHeight();
                    if (w < minPx || h < minPx || (w * h) < (minPx * minPx * 2)) {
                        continue;
                    }
                    BufferedImage buffered = imgObj.getImage();
                    if (buffered == null) {
                        continue;
                    }
                    byte[] pngBytes = encodePng(buffered);
                    if (pngBytes.length == 0) {
                        continue;
                    }
                    String hash = sha256Hex(pngBytes);
                    // Deduplicate repeated header/footer logos across PDF pages
                    if (!seenHashes.add(hash)) {
                        continue;
                    }
                    int idx = assets.size();
                    assets.add(new ExtractedAsset(
                            idx,
                            "PDF_EMBEDDED",
                            baseName(docFileName) + "-p" + pageNo + "-img" + (idx + 1) + ".png",
                            "image/png",
                            "png",
                            pngBytes,
                            w,
                            h,
                            pageNo,
                            hash,
                            captionSnippet
                    ));
                } else if (xObj instanceof PDFormXObject formObj) {
                    extractPdfResourcesImages(
                            formObj.getResources(), depth + 1, pageNo, minPx, captionSnippet, docFileName, seenHashes, assets);
                }
            } catch (Exception ignored) {
                // Skip unreadable single XObject without aborting the document
            }
        }
    }

    private ParseOutcome parseDocx(String fileName, byte[] rawBytes) {
        List<ExtractedTextBlock> blocks = new ArrayList<>();
        List<ExtractedAsset> assets = new ArrayList<>();
        Set<String> seenHashes = new HashSet<>();
        StringBuilder fullText = new StringBuilder();
        StringBuilder paraBuffer = new StringBuilder();
        String currentHeading = "";
        int minPx = Math.max(32, minEmbeddedImagePx);

        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(rawBytes))) {
            for (IBodyElement elem : doc.getBodyElements()) {
                if (elem instanceof XWPFParagraph para) {
                    String text = para.getText() == null ? "" : para.getText().trim();
                    String style = para.getStyle() == null ? "" : para.getStyle().toLowerCase(Locale.ROOT);
                    boolean isHeading = style.startsWith("heading") || style.startsWith("标题");
                    if (isHeading && !text.isEmpty()) {
                        flushTextBuffer(paraBuffer, currentHeading, null, blocks);
                        currentHeading = text;
                        paraBuffer.append("## ").append(text).append("\n");
                        fullText.append("## ").append(text).append("\n");
                    } else if (!text.isEmpty()) {
                        paraBuffer.append(text).append("\n");
                        fullText.append(text).append("\n");
                    }
                    for (XWPFRun run : para.getRuns()) {
                        for (XWPFPicture pic : run.getEmbeddedPictures()) {
                            XWPFPictureData picData = pic.getPictureData();
                            if (picData != null && picData.getData() != null) {
                                addOfficePictureAsset(
                                        picData.getData(),
                                        picData.getFileName(),
                                        null,
                                        minPx,
                                        text.isEmpty() ? currentHeading : text,
                                        seenHashes,
                                        assets);
                            }
                        }
                    }
                } else if (elem instanceof XWPFTable table) {
                    flushTextBuffer(paraBuffer, currentHeading, null, blocks);
                    String mdTable = xwpfTableToMarkdown(table, currentHeading);
                    if (!mdTable.isBlank()) {
                        blocks.add(new ExtractedTextBlock("TABLE", mdTable, null, currentHeading));
                        fullText.append(mdTable).append("\n\n");
                    }
                }
            }
            flushTextBuffer(paraBuffer, currentHeading, null, blocks);
        } catch (Exception ex) {
            throw new CommonException(422, "KNOWLEDGE_VALIDATION_FAILED", "Word (.docx) 文档解析失败");
        }
        return new ParseOutcome(fullText.toString().trim(), blocks, assets);
    }

    private ParseOutcome parsePptx(String fileName, byte[] rawBytes) {
        List<ExtractedTextBlock> blocks = new ArrayList<>();
        List<ExtractedAsset> assets = new ArrayList<>();
        Set<String> seenHashes = new HashSet<>();
        StringBuilder fullText = new StringBuilder();
        int minPx = Math.max(32, minEmbeddedImagePx);

        try (XMLSlideShow ppt = new XMLSlideShow(new ByteArrayInputStream(rawBytes))) {
            List<XSLFSlide> slides = ppt.getSlides();
            for (int i = 0; i < slides.size(); i++) {
                int slideNo = i + 1;
                XSLFSlide slide = slides.get(i);
                String slideTitle = slide.getTitle() == null ? "" : slide.getTitle().trim();
                String heading = slideTitle.isEmpty() ? ("幻灯片 " + slideNo) : ("幻灯片 " + slideNo + ": " + slideTitle);
                StringBuilder slideText = new StringBuilder();
                if (!slideTitle.isEmpty()) {
                    slideText.append("## ").append(slideTitle).append("\n");
                }
                for (XSLFShape shape : slide.getShapes()) {
                    if (shape instanceof XSLFTextShape textShape) {
                        String t = textShape.getText() == null ? "" : textShape.getText().trim();
                        if (!t.isEmpty() && !t.equals(slideTitle)) {
                            slideText.append(t).append("\n");
                        }
                    } else if (shape instanceof XSLFTable table) {
                        String mdTable = xslfTableToMarkdown(table, heading);
                        if (!mdTable.isBlank()) {
                            blocks.add(new ExtractedTextBlock("TABLE", mdTable, slideNo, heading));
                            fullText.append(mdTable).append("\n\n");
                        }
                    } else if (shape instanceof XSLFPictureShape picShape) {
                        XSLFPictureData picData = picShape.getPictureData();
                        if (picData != null && picData.getData() != null) {
                            addOfficePictureAsset(
                                    picData.getData(),
                                    picData.getFileName(),
                                    slideNo,
                                    minPx,
                                    snippet(slideText.toString(), 320),
                                    seenHashes,
                                    assets);
                        }
                    }
                }
                String finalSlideText = slideText.toString().trim();
                if (!finalSlideText.isEmpty()) {
                    blocks.add(new ExtractedTextBlock("TEXT", finalSlideText, slideNo, heading));
                    fullText.append(finalSlideText).append("\n\n");
                }
            }
        } catch (Exception ex) {
            throw new CommonException(422, "KNOWLEDGE_VALIDATION_FAILED", "PPT (.pptx) 演示文稿解析失败");
        }
        return new ParseOutcome(fullText.toString().trim(), blocks, assets);
    }

    private ParseOutcome parseXlsx(String fileName, byte[] rawBytes) {
        List<ExtractedTextBlock> blocks = new ArrayList<>();
        List<ExtractedAsset> assets = new ArrayList<>();
        Set<String> seenHashes = new HashSet<>();
        StringBuilder fullText = new StringBuilder();
        DataFormatter formatter = new DataFormatter();
        int minPx = Math.max(32, minEmbeddedImagePx);

        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(rawBytes))) {
            for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                Sheet sheet = wb.getSheetAt(s);
                String sheetName = sheet.getSheetName() == null ? ("Sheet" + (s + 1)) : sheet.getSheetName().trim();
                List<List<String>> matrix = new ArrayList<>();
                int maxCols = 0;
                for (Row row : sheet) {
                    int lastCell = row.getLastCellNum();
                    if (lastCell <= 0) {
                        continue;
                    }
                    List<String> cells = new ArrayList<>();
                    boolean anyNonEmpty = false;
                    for (int c = 0; c < Math.min(lastCell, 64); c++) {
                        Cell cell = row.getCell(c);
                        String val = cell == null ? "" : cleanCell(formatter.formatCellValue(cell));
                        if (!val.isEmpty()) {
                            anyNonEmpty = true;
                        }
                        cells.add(val);
                    }
                    if (anyNonEmpty) {
                        maxCols = Math.max(maxCols, cells.size());
                        matrix.add(cells);
                    }
                }
                if (!matrix.isEmpty() && maxCols > 0) {
                    String md = buildMarkdownTable("# 工作表: " + sheetName, matrix, maxCols);
                    blocks.add(new ExtractedTextBlock("TABLE", md, s + 1, sheetName));
                    fullText.append(md).append("\n\n");
                }
            }
            for (XSSFPictureData pic : wb.getAllPictures()) {
                if (pic != null && pic.getData() != null) {
                    addOfficePictureAsset(
                            pic.getData(),
                            "sheet-image." + pic.suggestFileExtension(),
                            null,
                            minPx,
                            baseName(fileName),
                            seenHashes,
                            assets);
                }
            }
        } catch (Exception ex) {
            throw new CommonException(422, "KNOWLEDGE_VALIDATION_FAILED", "Excel (.xlsx) 表格解析失败");
        }
        return new ParseOutcome(fullText.toString().trim(), blocks, assets);
    }

    private ParseOutcome parseCsv(String fileName, byte[] rawBytes) {
        String text = new String(rawBytes, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return new ParseOutcome("", List.of(), List.of());
        }
        String[] lines = text.split("\r?\n");
        List<List<String>> matrix = new ArrayList<>();
        int maxCols = 0;
        for (String line : lines) {
            if (line.isBlank()) {
                continue;
            }
            String[] cols = line.split(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)", -1);
            List<String> row = new ArrayList<>(cols.length);
            for (String col : cols) {
                String c = col.trim();
                if (c.startsWith("\"") && c.endsWith("\"") && c.length() >= 2) {
                    c = c.substring(1, c.length() - 1).replace("\"\"", "\"");
                }
                row.add(cleanCell(c));
            }
            maxCols = Math.max(maxCols, row.size());
            matrix.add(row);
        }
        if (matrix.isEmpty() || maxCols == 0) {
            return parsePlainOrMarkdown(rawBytes);
        }
        String md = buildMarkdownTable("# 数据表: " + baseName(fileName), matrix, maxCols);
        return new ParseOutcome(md, List.of(new ExtractedTextBlock("TABLE", md, null, baseName(fileName))), List.of());
    }

    private ParseOutcome parsePlainOrMarkdown(byte[] rawBytes) {
        String text = new String(rawBytes, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return new ParseOutcome("", List.of(), List.of());
        }
        return new ParseOutcome(text, List.of(new ExtractedTextBlock("TEXT", text, null, "")), List.of());
    }

    private static void addOfficePictureAsset(
            byte[] bytes,
            String rawName,
            Integer pageNo,
            int minPx,
            String caption,
            Set<String> seenHashes,
            List<ExtractedAsset> assets) {
        if (bytes == null || bytes.length == 0 || assets.size() >= 120) {
            return;
        }
        String ext = extensionOf(rawName);
        if (ext.isEmpty()) {
            ext = sniffImageExtension(bytes);
        }
        if (!Set.of("png", "jpg", "jpeg", "webp", "gif").contains(ext)) {
            return;
        }
        String mime = switch (ext) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "webp" -> "image/webp";
            case "gif" -> "image/gif";
            default -> "image/png";
        };
        ImageDimensions dims = inspectDimensions(bytes, mime);
        if (dims != null && (dims.width() < minPx || dims.height() < minPx)) {
            return;
        }
        String hash = sha256Hex(bytes);
        if (!seenHashes.add(hash)) {
            return;
        }
        int idx = assets.size();
        String safeName = (rawName == null || rawName.isBlank()) ? ("embedded-" + (idx + 1) + "." + ext) : rawName;
        assets.add(new ExtractedAsset(
                idx,
                "OFFICE_EMBEDDED",
                safeName,
                mime,
                ext,
                bytes,
                dims == null ? null : dims.width(),
                dims == null ? null : dims.height(),
                pageNo,
                hash,
                caption == null ? "" : snippet(caption, 360)
        ));
    }

    /**
     * Downscales large images in memory for compact OpenAI Vision payload delivery while keeping originals intact in S3.
     */
    public static byte[] downscaleForVisionIfNeeded(byte[] imageBytes, String mimeType, int maxLongEdge) {
        if (imageBytes == null || imageBytes.length == 0) {
            return new byte[0];
        }
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(imageBytes));
            if (src == null) {
                return imageBytes;
            }
            int w = src.getWidth();
            int h = src.getHeight();
            int longest = Math.max(w, h);
            if (longest <= maxLongEdge && imageBytes.length <= 1_200_000) {
                return imageBytes;
            }
            double ratio = longest > maxLongEdge ? ((double) maxLongEdge / longest) : 1.0;
            int nw = Math.max(1, (int) Math.round(w * ratio));
            int nh = Math.max(1, (int) Math.round(h * ratio));
            BufferedImage scaled = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
            Graphics2D g2d = scaled.createGraphics();
            try {
                g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g2d.drawImage(src, 0, 0, nw, nh, java.awt.Color.WHITE, null);
            } finally {
                g2d.dispose();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!ImageIO.write(scaled, "jpg", out)) {
                ImageIO.write(scaled, "png", out);
            }
            return out.size() > 0 ? out.toByteArray() : imageBytes;
        } catch (Exception ex) {
            return imageBytes;
        }
    }

    public static ImageDimensions inspectDimensions(byte[] bytes, String mimeType) {
        if (bytes == null || bytes.length < 16) {
            return null;
        }
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
            if (img != null) {
                return new ImageDimensions(img.getWidth(), img.getHeight());
            }
        } catch (IOException invalidImage) {
            // A missing or incompatible ImageIO reader can still leave a readable WebP header.
        }
        // Lightweight WebP RIFF VP8X/VP8/VP8L header fallback when ImageIO has no WebP plugin
        if (bytes.length >= 30
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            if (bytes[12] == 'V' && bytes[13] == 'P' && bytes[14] == '8' && bytes[15] == 'X') {
                int w = 1 + ((bytes[24] & 0xFF) | ((bytes[25] & 0xFF) << 8) | ((bytes[26] & 0xFF) << 16));
                int h = 1 + ((bytes[27] & 0xFF) | ((bytes[28] & 0xFF) << 8) | ((bytes[29] & 0xFF) << 16));
                return new ImageDimensions(w, h);
            }
            if (bytes[12] == 'V' && bytes[13] == 'P' && bytes[14] == '8' && bytes[15] == ' ') {
                ByteBuffer bb = ByteBuffer.wrap(bytes, 26, 4).order(ByteOrder.LITTLE_ENDIAN);
                int w = bb.getShort() & 0x3FFF;
                int h = bb.getShort() & 0x3FFF;
                if (w > 0 && h > 0) {
                    return new ImageDimensions(w, h);
                }
            }
        }
        return null;
    }

    private static String xwpfTableToMarkdown(XWPFTable table, String heading) {
        List<List<String>> matrix = new ArrayList<>();
        int maxCols = 0;
        for (XWPFTableRow row : table.getRows()) {
            List<String> cells = new ArrayList<>();
            boolean nonEmpty = false;
            for (XWPFTableCell cell : row.getTableCells()) {
                String v = cleanCell(cell.getText());
                if (!v.isEmpty()) {
                    nonEmpty = true;
                }
                cells.add(v);
            }
            if (nonEmpty) {
                maxCols = Math.max(maxCols, cells.size());
                matrix.add(cells);
            }
        }
        if (matrix.isEmpty() || maxCols == 0) {
            return "";
        }
        String banner = (heading == null || heading.isBlank()) ? "" : ("# 表格: " + heading);
        return buildMarkdownTable(banner, matrix, maxCols);
    }

    private static String xslfTableToMarkdown(XSLFTable table, String heading) {
        List<List<String>> matrix = new ArrayList<>();
        int maxCols = 0;
        for (XSLFTableRow row : table.getRows()) {
            List<String> cells = new ArrayList<>();
            boolean nonEmpty = false;
            for (XSLFTableCell cell : row.getCells()) {
                String v = cleanCell(cell.getText());
                if (!v.isEmpty()) {
                    nonEmpty = true;
                }
                cells.add(v);
            }
            if (nonEmpty) {
                maxCols = Math.max(maxCols, cells.size());
                matrix.add(cells);
            }
        }
        if (matrix.isEmpty() || maxCols == 0) {
            return "";
        }
        return buildMarkdownTable("# " + heading, matrix, maxCols);
    }

    private static String buildMarkdownTable(String banner, List<List<String>> matrix, int cols) {
        StringBuilder sb = new StringBuilder();
        if (banner != null && !banner.isBlank()) {
            sb.append(banner).append("\n");
        }
        List<String> header = matrix.getFirst();
        sb.append("|");
        for (int c = 0; c < cols; c++) {
            String h = c < header.size() && !header.get(c).isEmpty() ? header.get(c) : ("列" + (c + 1));
            sb.append(" ").append(h).append(" |");
        }
        sb.append("\n|");
        for (int c = 0; c < cols; c++) {
            sb.append(" --- |");
        }
        sb.append("\n");
        for (int r = 1; r < matrix.size(); r++) {
            List<String> row = matrix.get(r);
            sb.append("|");
            for (int c = 0; c < cols; c++) {
                String v = c < row.size() ? row.get(c) : "";
                sb.append(" ").append(v).append(" |");
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    private static void flushTextBuffer(
            StringBuilder buf, String heading, Integer pageNo, List<ExtractedTextBlock> blocks) {
        String s = buf.toString().trim();
        buf.setLength(0);
        if (!s.isEmpty()) {
            blocks.add(new ExtractedTextBlock("TEXT", s, pageNo, heading));
        }
    }

    private static byte[] encodePng(BufferedImage img) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static String cleanCell(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("|", "\\|").replaceAll("\\s+", " ").trim();
    }

    private static String snippet(String text, int maxLen) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String clean = text.replaceAll("\\s+", " ").trim();
        return clean.length() <= maxLen ? clean : clean.substring(0, maxLen);
    }

    public static String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).trim().toLowerCase(Locale.ROOT);
    }

    private static String baseName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return "document";
        }
        int slash = Math.max(fileName.lastIndexOf('/'), fileName.lastIndexOf('\\'));
        String n = slash >= 0 ? fileName.substring(slash + 1) : fileName;
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    private static String mimeToExt(String mime) {
        if (mime == null) {
            return "png";
        }
        if (mime.contains("jpeg") || mime.contains("jpg")) {
            return "jpg";
        }
        if (mime.contains("webp")) {
            return "webp";
        }
        if (mime.contains("gif")) {
            return "gif";
        }
        return "png";
    }

    private static String sniffImageExtension(byte[] b) {
        if (b.length >= 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
            return "png";
        }
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) {
            return "jpg";
        }
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W') {
            return "webp";
        }
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8') {
            return "gif";
        }
        return "";
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
