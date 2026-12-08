package com.mei.zhgy.service.docupload;

import org.apache.pdfbox.contentstream.PDFStreamEngine;
import org.apache.pdfbox.contentstream.operator.DrawObject;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.contentstream.operator.state.Concatenate;
import org.apache.pdfbox.contentstream.operator.state.Restore;
import org.apache.pdfbox.contentstream.operator.state.Save;
import org.apache.pdfbox.contentstream.operator.state.SetGraphicsStateParameters;
import org.apache.pdfbox.contentstream.operator.state.SetMatrix;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.util.Matrix;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTableCell;
import org.apache.poi.xslf.usermodel.XSLFTableRow;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFPicture;
import org.apache.poi.xwpf.usermodel.XWPFPictureData;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-format document validator, Fast-Lane text/table extractor, and Deep-Lane
 * visual/bbox layout extractor for PDF, DOCX, PPTX, TXT, MD, and standalone images.
 */
@Component
public class DocumentLayoutExtractor {
    private static final Logger log = LoggerFactory.getLogger(DocumentLayoutExtractor.class);

    public static final Set<String> ALLOWED_EXTENSIONS = Set.of(
            "pdf", "docx", "pptx", "txt", "md", "markdown", "jpg", "jpeg", "png", "webp"
    );
    public static final int MAX_IMAGE_LONG_EDGE = 1280;
    private static final int MIN_EMBEDDED_IMAGE_PX = 64;

    private static final Pattern FIGURE_REF_PATTERN = Pattern.compile(
            "(?:如|见|参看|参考)?(?:图|Fig\\.?|Figure)\\s*([0-9]+(?:[.\\-][0-9]+)*)|下图所示|上图所示|如图所示",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern TABLE_REF_PATTERN = Pattern.compile(
            "(?:如|见|参看|参考)?(?:表|Table)\\s*([0-9]+(?:[.\\-][0-9]+)*)|下表所示|上表所示|如表所示",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CAPTION_LINE_PATTERN = Pattern.compile(
            "^(?:图|表|Fig\\.?|Figure|Table)\\s*[0-9]+(?:[.\\-][0-9]+)*\\s*[:：.\\s].*",
            Pattern.CASE_INSENSITIVE
    );

    public static String extensionOf(String fileName) {
        if (fileName == null) return "";
        int dot = fileName.lastIndexOf('.');
        return (dot < 0 || dot == fileName.length() - 1) ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public static boolean isAllowedExtension(String fileName) {
        return ALLOWED_EXTENSIONS.contains(extensionOf(fileName));
    }

    public static boolean isImageExtension(String fileName) {
        String ext = extensionOf(fileName);
        return "jpg".equals(ext) || "jpeg".equals(ext) || "png".equals(ext) || "webp".equals(ext);
    }

    public static String inferContentType(String fileName) {
        return switch (extensionOf(fileName)) {
            case "pdf" -> "application/pdf";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "md", "markdown" -> "text/markdown";
            case "txt" -> "text/plain";
            case "png" -> "image/png";
            case "webp" -> "image/webp";
            case "jpg", "jpeg" -> "image/jpeg";
            default -> "application/octet-stream";
        };
    }

    /** Magic-byte verification to prevent spoofed file extensions. */
    public boolean verifyMagicBytes(String fileName, byte[] bytes) {
        if (bytes == null || bytes.length < 4) return false;
        String ext = extensionOf(fileName);
        return switch (ext) {
            case "pdf" -> bytes.length >= 5
                    && bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D' && bytes[3] == 'F' && bytes[4] == '-';
            case "docx", "pptx" -> (bytes[0] & 0xFF) == 0x50 && (bytes[1] & 0xFF) == 0x4B
                    && ((bytes[2] & 0xFF) == 0x03 || (bytes[2] & 0xFF) == 0x05 || (bytes[2] & 0xFF) == 0x07);
            case "jpg", "jpeg" -> (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF;
            case "png" -> bytes.length >= 8
                    && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47;
            case "webp" -> bytes.length >= 12
                    && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                    && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P';
            case "txt", "md", "markdown" -> !looksBinary(bytes);
            default -> false;
        };
    }

    /**
     * Fast-Lane text extraction (target 1–3s, skips heavy OCR/VLM).
     */
    public FastExtractResult extractFastText(String fileName, byte[] bytes) throws IOException {
        String ext = extensionOf(fileName);
        if (isImageExtension(fileName)) {
            return new FastExtractResult("", List.of(), List.of(), 1, true, true);
        }
        if ("txt".equals(ext) || "md".equals(ext) || "markdown".equals(ext)) {
            String full = normalizeText(new String(bytes, StandardCharsets.UTF_8));
            List<ExtractedTable> tables = extractMarkdownTables(full, 1);
            return new FastExtractResult(full, List.of(new PageText(1, full)), tables, 1, false, !tables.isEmpty());
        }
        if ("pdf".equals(ext)) {
            try (PDDocument doc = PDDocument.load(new ByteArrayInputStream(bytes))) {
                int pages = doc.getNumberOfPages();
                PDFTextStripper stripper = new PDFTextStripper();
                List<PageText> pageTexts = new ArrayList<>();
                StringBuilder all = new StringBuilder();
                int readableChars = 0;
                for (int p = 1; p <= pages; p++) {
                    stripper.setStartPage(p);
                    stripper.setEndPage(p);
                    String txt = normalizeText(stripper.getText(doc));
                    pageTexts.add(new PageText(p, txt));
                    readableChars += txt.replaceAll("\\s+", "").length();
                    if (!txt.isEmpty()) {
                        if (all.length() > 0) all.append("\n\n");
                        all.append(txt);
                    }
                }
                boolean isScanned = pages > 0 && (readableChars < Math.max(40, pages * 20));
                boolean hasImages = isScanned || hasPdfImages(doc);
                return new FastExtractResult(all.toString(), pageTexts, List.of(), Math.max(1, pages), isScanned, hasImages);
            }
        }
        if ("docx".equals(ext)) {
            try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
                StringBuilder all = new StringBuilder();
                List<ExtractedTable> tables = new ArrayList<>();
                int tableSeq = 0;
                for (IBodyElement el : doc.getBodyElements()) {
                    if (el instanceof XWPFParagraph p) {
                        String t = normalizeText(p.getText());
                        if (!t.isEmpty()) {
                            if (all.length() > 0) all.append('\n');
                            all.append(t);
                        }
                    } else if (el instanceof XWPFTable table) {
                        tableSeq++;
                        String md = docxTableToMarkdown(table);
                        if (!md.isBlank()) {
                            tables.add(new ExtractedTable(1, "表" + tableSeq, md));
                            if (all.length() > 0) all.append("\n\n");
                            all.append(md);
                        }
                    }
                }
                boolean hasPics = !doc.getAllPictures().isEmpty() || !tables.isEmpty();
                String full = all.toString();
                boolean isScanned = full.replaceAll("\\s+", "").length() < 20 && !doc.getAllPictures().isEmpty();
                return new FastExtractResult(full, List.of(new PageText(1, full)), tables, 1, isScanned, hasPics);
            }
        }
        if ("pptx".equals(ext)) {
            try (XMLSlideShow ppt = new XMLSlideShow(new ByteArrayInputStream(bytes))) {
                List<PageText> pageTexts = new ArrayList<>();
                List<ExtractedTable> tables = new ArrayList<>();
                StringBuilder all = new StringBuilder();
                boolean hasPics = false;
                int slideNum = 0;
                for (XSLFSlide slide : ppt.getSlides()) {
                    slideNum++;
                    StringBuilder sb = new StringBuilder();
                    for (XSLFShape shape : slide.getShapes()) {
                        if (shape instanceof XSLFTextShape textShape) {
                            String t = normalizeText(textShape.getText());
                            if (!t.isEmpty()) {
                                if (sb.length() > 0) sb.append('\n');
                                sb.append(t);
                            }
                        } else if (shape instanceof XSLFTable tbl) {
                            String md = pptxTableToMarkdown(tbl);
                            if (!md.isBlank()) {
                                tables.add(new ExtractedTable(slideNum, "第" + slideNum + "页表格", md));
                                if (sb.length() > 0) sb.append("\n\n");
                                sb.append(md);
                            }
                        } else if (shape instanceof XSLFPictureShape) {
                            hasPics = true;
                        }
                    }
                    String st = sb.toString();
                    pageTexts.add(new PageText(slideNum, st));
                    if (!st.isEmpty()) {
                        if (all.length() > 0) all.append("\n\n");
                        all.append(st);
                    }
                }
                boolean isScanned = all.toString().replaceAll("\\s+", "").length() < 20 && hasPics;
                return new FastExtractResult(all.toString(), pageTexts, tables, Math.max(1, slideNum), isScanned, hasPics || !tables.isEmpty());
            }
        }
        throw new IllegalArgumentException("不支持的文件类型：" + fileName);
    }

    /**
     * Deep-Lane visual + layout extraction: crops embedded images/charts with normalized bboxes,
     * compresses long edge <= 1280px, captures captions and surrounding paragraphs, and merges intact tables.
     */
    public DeepLayoutResult extractDeepLayout(String fileName, byte[] bytes, int maxVisualUnits) throws IOException {
        int cap = Math.max(1, Math.min(24, maxVisualUnits <= 0 ? 12 : maxVisualUnits));
        FastExtractResult fast = extractFastText(fileName, bytes);
        List<ExtractedVisual> visuals = new ArrayList<>();
        String ext = extensionOf(fileName);

        if (isImageExtension(fileName)) {
            CompressedImage compressed = compressToMaxEdge(bytes, MAX_IMAGE_LONG_EDGE);
            if (compressed != null) {
                visuals.add(new ExtractedVisual(1, new double[]{0.0, 0.0, 1.0, 1.0},
                        fileName, "", compressed.bytes(), "image/jpeg", compressed.width(), compressed.height(), true));
            }
            return new DeepLayoutResult(fast.pageTexts(), fast.tables(), visuals, fast.pageCount(), true);
        }

        if ("pdf".equals(ext)) {
            try (PDDocument doc = PDDocument.load(new ByteArrayInputStream(bytes))) {
                int pages = doc.getNumberOfPages();
                PDFRenderer renderer = new PDFRenderer(doc);
                for (int pIdx = 0; pIdx < pages && visuals.size() < cap; pIdx++) {
                    int pageNum = pIdx + 1;
                    PDPage page = doc.getPage(pIdx);
                    String pageText = pIdx < fast.pageTexts().size() ? fast.pageTexts().get(pIdx).text() : "";
                    boolean pageIsScanned = pageText.replaceAll("\\s+", "").length() < 25;

                    List<PdfImagePlacement> embedded = extractPdfPageImages(page);
                    if (!embedded.isEmpty() && !pageIsScanned) {
                        for (PdfImagePlacement img : embedded) {
                            if (visuals.size() >= cap) break;
                            if (img.width < MIN_EMBEDDED_IMAGE_PX || img.height < MIN_EMBEDDED_IMAGE_PX) continue;
                            CompressedImage comp = compressBufferedImage(img.image, MAX_IMAGE_LONG_EDGE);
                            if (comp == null) continue;
                            String caption = guessCaptionFromPageText(pageText, visuals.size() + 1);
                            visuals.add(new ExtractedVisual(
                                    pageNum, img.bbox, caption, truncate(pageText, 600),
                                    comp.bytes(), "image/jpeg", comp.width(), comp.height(), false
                            ));
                        }
                    } else if (pageIsScanned || looksLikeChartOrTablePage(pageText)) {
                        try {
                            BufferedImage rendered = renderer.renderImageWithDPI(pIdx, 150, ImageType.RGB);
                            CompressedImage comp = compressBufferedImage(rendered, MAX_IMAGE_LONG_EDGE);
                            if (comp != null) {
                                String caption = pageIsScanned
                                        ? "第 " + pageNum + " 页扫描件"
                                        : guessCaptionFromPageText(pageText, visuals.size() + 1);
                                visuals.add(new ExtractedVisual(
                                        pageNum, new double[]{0.0, 0.0, 1.0, 1.0}, caption,
                                        truncate(pageText, 600), comp.bytes(), "image/jpeg",
                                        comp.width(), comp.height(), pageIsScanned
                                ));
                            }
                        } catch (Exception ex) {
                            log.debug("PDF page {} rasterization skipped: {}", pageNum, ex.getMessage());
                        }
                    }
                }
            }
            return new DeepLayoutResult(fast.pageTexts(), fast.tables(), visuals, fast.pageCount(), fast.isScanned());
        }

        if ("docx".equals(ext)) {
            try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
                List<XWPFParagraph> paragraphs = doc.getParagraphs();
                for (int i = 0; i < paragraphs.size() && visuals.size() < cap; i++) {
                    XWPFParagraph para = paragraphs.get(i);
                    for (XWPFRun run : para.getRuns()) {
                        for (XWPFPicture pic : run.getEmbeddedPictures()) {
                            if (visuals.size() >= cap) break;
                            XWPFPictureData data = pic.getPictureData();
                            if (data == null || data.getData() == null) continue;
                            CompressedImage comp = compressToMaxEdge(data.getData(), MAX_IMAGE_LONG_EDGE);
                            if (comp == null || comp.width() < MIN_EMBEDDED_IMAGE_PX || comp.height() < MIN_EMBEDDED_IMAGE_PX) {
                                continue;
                            }
                            String prevText = i > 0 ? normalizeText(paragraphs.get(i - 1).getText()) : "";
                            String nextText = i + 1 < paragraphs.size() ? normalizeText(paragraphs.get(i + 1).getText()) : "";
                            String caption = CAPTION_LINE_PATTERN.matcher(nextText).matches() ? nextText
                                    : CAPTION_LINE_PATTERN.matcher(prevText).matches() ? prevText
                                    : (pic.getDescription() != null ? pic.getDescription().trim() : "");
                            String surrounding = (prevText + "\n" + nextText).trim();
                            visuals.add(new ExtractedVisual(
                                    1, new double[]{0.05, 0.05, 0.95, 0.95}, caption, truncate(surrounding, 600),
                                    comp.bytes(), "image/jpeg", comp.width(), comp.height(), false
                            ));
                        }
                    }
                }
            }
            return new DeepLayoutResult(fast.pageTexts(), fast.tables(), visuals, fast.pageCount(), fast.isScanned());
        }

        if ("pptx".equals(ext)) {
            try (XMLSlideShow ppt = new XMLSlideShow(new ByteArrayInputStream(bytes))) {
                Dimension pageSize = ppt.getPageSize();
                double sw = Math.max(1.0, pageSize.getWidth());
                double sh = Math.max(1.0, pageSize.getHeight());
                int slideNum = 0;
                for (XSLFSlide slide : ppt.getSlides()) {
                    slideNum++;
                    String slideText = slideNum - 1 < fast.pageTexts().size() ? fast.pageTexts().get(slideNum - 1).text() : "";
                    for (XSLFShape shape : slide.getShapes()) {
                        if (visuals.size() >= cap) break;
                        if (shape instanceof XSLFPictureShape pic && pic.getPictureData() != null) {
                            CompressedImage comp = compressToMaxEdge(pic.getPictureData().getData(), MAX_IMAGE_LONG_EDGE);
                            if (comp == null || comp.width() < MIN_EMBEDDED_IMAGE_PX || comp.height() < MIN_EMBEDDED_IMAGE_PX) continue;
                            Rectangle2D anchor = pic.getAnchor();
                            double[] bbox = anchor == null ? new double[]{0, 0, 1, 1} : new double[]{
                                    clamp01(anchor.getX() / sw),
                                    clamp01(anchor.getY() / sh),
                                    clamp01((anchor.getX() + anchor.getWidth()) / sw),
                                    clamp01((anchor.getY() + anchor.getHeight()) / sh)
                            };
                            String caption = guessCaptionFromPageText(slideText, visuals.size() + 1);
                            visuals.add(new ExtractedVisual(
                                    slideNum, bbox, caption, truncate(slideText, 600),
                                    comp.bytes(), "image/jpeg", comp.width(), comp.height(), false
                            ));
                        }
                    }
                }
            }
            return new DeepLayoutResult(fast.pageTexts(), fast.tables(), visuals, fast.pageCount(), fast.isScanned());
        }

        return new DeepLayoutResult(fast.pageTexts(), fast.tables(), visuals, fast.pageCount(), fast.isScanned());
    }

    /**
     * Links text chunks <-> media units via:
     * 1) Explicit body reference regex ("如图 3-2", "见表 1", "下图所示", "Fig. 2")
     * 2) Caption / same-page proximity binding
     */
    public List<ChunkMediaLinkCandidate> linkChunksToMedia(List<ChunkCandidate> chunks, List<MediaRefCandidate> mediaUnits) {
        if (chunks == null || chunks.isEmpty() || mediaUnits == null || mediaUnits.isEmpty()) return List.of();
        Map<String, ChunkMediaLinkCandidate> links = new LinkedHashMap<>();

        for (ChunkCandidate chunk : chunks) {
            String text = chunk.content() == null ? "" : chunk.content();
            // 1. Regex reference scan
            Matcher figM = FIGURE_REF_PATTERN.matcher(text);
            while (figM.find()) {
                String num = figM.group(1);
                for (MediaRefCandidate m : mediaUnits) {
                    if (matchesLabelOrPage(m, num, chunk.pageNum(), false)) {
                        String key = chunk.chunkId() + "|" + m.mediaId();
                        links.putIfAbsent(key, new ChunkMediaLinkCandidate(chunk.chunkId(), m.mediaId(), "TEXT_REF_REGEX"));
                    }
                }
            }
            Matcher tblM = TABLE_REF_PATTERN.matcher(text);
            while (tblM.find()) {
                String num = tblM.group(1);
                for (MediaRefCandidate m : mediaUnits) {
                    if ("TABLE".equals(m.mediaType()) && matchesLabelOrPage(m, num, chunk.pageNum(), true)) {
                        String key = chunk.chunkId() + "|" + m.mediaId();
                        links.putIfAbsent(key, new ChunkMediaLinkCandidate(chunk.chunkId(), m.mediaId(), "TEXT_REF_REGEX"));
                    }
                }
            }
            // 2. Caption proximity / same-page binding
            for (MediaRefCandidate m : mediaUnits) {
                if (m.pageNum() == chunk.pageNum()) {
                    String cap = m.caption() == null ? "" : m.caption().trim();
                    String linkType = (!cap.isEmpty() && text.contains(cap.substring(0, Math.min(10, cap.length()))))
                            ? "CAPTION_PROXIMITY" : "SAME_PAGE";
                    String key = chunk.chunkId() + "|" + m.mediaId();
                    links.putIfAbsent(key, new ChunkMediaLinkCandidate(chunk.chunkId(), m.mediaId(), linkType));
                }
            }
        }
        return new ArrayList<>(links.values());
    }

    private boolean matchesLabelOrPage(MediaRefCandidate m, String refNum, int chunkPage, boolean tableOnly) {
        if (tableOnly && !"TABLE".equals(m.mediaType())) return false;
        String cap = m.caption() == null ? "" : m.caption();
        if (refNum != null && !refNum.isBlank()) {
            if (cap.contains(refNum)) return true;
        }
        return Math.abs(m.pageNum() - chunkPage) <= 1;
    }

    private boolean hasPdfImages(PDDocument doc) {
        int limit = Math.min(doc.getNumberOfPages(), 15);
        for (int i = 0; i < limit; i++) {
            var res = doc.getPage(i).getResources();
            if (res == null) continue;
            for (COSName name : res.getXObjectNames()) {
                try {
                    if (res.isImageXObject(name)) return true;
                } catch (Exception ignored) { }
            }
        }
        return false;
    }

    private List<PdfImagePlacement> extractPdfPageImages(PDPage page) {
        List<PdfImagePlacement> found = new ArrayList<>();
        PDRectangle mediaBox = page.getMediaBox();
        double pw = Math.max(1.0, mediaBox.getWidth());
        double ph = Math.max(1.0, mediaBox.getHeight());
        try {
            PDFStreamEngine engine = new PDFStreamEngine() {
                {
                    addOperator(new Concatenate());
                    addOperator(new DrawObject());
                    addOperator(new SetGraphicsStateParameters());
                    addOperator(new Save());
                    addOperator(new Restore());
                    addOperator(new SetMatrix());
                }

                @Override
                protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
                    if ("Do".equals(operator.getName()) && !operands.isEmpty() && operands.get(0) instanceof COSName objName) {
                        PDXObject xobj = getResources().getXObject(objName);
                        if (xobj instanceof PDImageXObject img) {
                            Matrix ctm = getGraphicsState().getCurrentTransformationMatrix();
                            float x = ctm.getTranslateX();
                            float y = ctm.getTranslateY();
                            float w = Math.abs(ctm.getScalingFactorX());
                            float h = Math.abs(ctm.getScalingFactorY());
                            // Convert PDF bottom-left origin to normalized top-left [x0, y0, x1, y1]
                            double x0 = clamp01(x / pw);
                            double x1 = clamp01((x + w) / pw);
                            double y0 = clamp01(1.0 - ((y + h) / ph));
                            double y1 = clamp01(1.0 - (y / ph));
                            if (x1 <= x0) { x0 = 0.05; x1 = 0.95; }
                            if (y1 <= y0) { y0 = 0.05; y1 = 0.95; }
                            BufferedImage bi = img.getImage();
                            if (bi != null) {
                                found.add(new PdfImagePlacement(bi, bi.getWidth(), bi.getHeight(), new double[]{
                                        round3(x0), round3(y0), round3(x1), round3(y1)
                                }));
                            }
                        }
                    } else {
                        super.processOperator(operator, operands);
                    }
                }
            };
            engine.processPage(page);
        } catch (Exception ex) {
            log.debug("PDF image bbox extraction failed: {}", ex.getMessage());
        }
        return found;
    }

    private boolean looksLikeChartOrTablePage(String pageText) {
        if (pageText == null || pageText.isBlank()) return false;
        return FIGURE_REF_PATTERN.matcher(pageText).find() || TABLE_REF_PATTERN.matcher(pageText).find();
    }

    private String guessCaptionFromPageText(String pageText, int index) {
        if (pageText == null || pageText.isBlank()) return "图 " + index;
        for (String line : pageText.split("\\n")) {
            String trimmed = line.trim();
            if (CAPTION_LINE_PATTERN.matcher(trimmed).matches()) {
                return truncate(trimmed, 120);
            }
        }
        return "图 " + index;
    }

    private List<ExtractedTable> extractMarkdownTables(String text, int pageNum) {
        List<ExtractedTable> tables = new ArrayList<>();
        String[] lines = text.split("\\n");
        StringBuilder current = new StringBuilder();
        boolean inTable = false;
        int seq = 0;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            boolean isPipeRow = line.startsWith("|") && line.endsWith("|") && line.chars().filter(c -> c == '|').count() >= 3;
            if (isPipeRow) {
                if (!inTable) { inTable = true; current.setLength(0); }
                if (current.length() > 0) current.append('\n');
                current.append(line);
            } else if (inTable) {
                if (current.toString().contains("---")) {
                    seq++;
                    tables.add(new ExtractedTable(pageNum, "表格 " + seq, current.toString()));
                }
                inTable = false;
            }
        }
        if (inTable && current.toString().contains("---")) {
            seq++;
            tables.add(new ExtractedTable(pageNum, "表格 " + seq, current.toString()));
        }
        return tables;
    }

    private String docxTableToMarkdown(XWPFTable table) {
        List<List<String>> rows = new ArrayList<>();
        for (XWPFTableRow r : table.getRows()) {
            List<String> cells = new ArrayList<>();
            for (XWPFTableCell c : r.getTableCells()) {
                cells.add(normalizeCell(c.getText()));
            }
            if (!cells.isEmpty()) rows.add(cells);
        }
        return rowsToMarkdown(rows);
    }

    private String pptxTableToMarkdown(XSLFTable table) {
        List<List<String>> rows = new ArrayList<>();
        for (XSLFTableRow r : table.getRows()) {
            List<String> cells = new ArrayList<>();
            for (XSLFTableCell c : r.getCells()) {
                cells.add(normalizeCell(c.getText()));
            }
            if (!cells.isEmpty()) rows.add(cells);
        }
        return rowsToMarkdown(rows);
    }

    private String rowsToMarkdown(List<List<String>> rows) {
        if (rows.isEmpty()) return "";
        int cols = rows.stream().mapToInt(List::size).max().orElse(0);
        if (cols == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            sb.append("| ");
            for (int c = 0; c < cols; c++) {
                String val = c < row.size() ? row.get(c) : "";
                sb.append(val).append(" | ");
            }
            sb.append('\n');
            if (r == 0) {
                sb.append("| ");
                for (int c = 0; c < cols; c++) sb.append("--- | ");
                sb.append('\n');
            }
        }
        return sb.toString().trim();
    }

    public CompressedImage compressToMaxEdge(byte[] rawBytes, int maxEdge) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(rawBytes));
            if (img == null) return null;
            return compressBufferedImage(img, maxEdge);
        } catch (Exception ex) {
            return null;
        }
    }

    public CompressedImage compressBufferedImage(BufferedImage src, int maxEdge) {
        if (src == null) return null;
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            double scale = Math.min(1.0, (double) maxEdge / Math.max(w, h));
            int tw = Math.max(1, (int) Math.round(w * scale));
            int th = Math.max(1, (int) Math.round(h * scale));

            BufferedImage rgb = new BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = rgb.createGraphics();
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, tw, th);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(src, 0, 0, tw, th, null);
            g.dispose();

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
            if (writers.hasNext()) {
                ImageWriter writer = writers.next();
                ImageWriteParam param = writer.getDefaultWriteParam();
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(0.84f);
                try (ImageOutputStream ios = ImageIO.createImageOutputStream(baos)) {
                    writer.setOutput(ios);
                    writer.write(null, new IIOImage(rgb, null, null), param);
                } finally {
                    writer.dispose();
                }
            } else {
                ImageIO.write(rgb, "jpg", baos);
            }
            return new CompressedImage(baos.toByteArray(), tw, th);
        } catch (Exception ex) {
            return null;
        }
    }

    private boolean looksBinary(byte[] bytes) {
        int check = Math.min(bytes.length, 1024);
        int control = 0;
        for (int i = 0; i < check; i++) {
            int b = bytes[i] & 0xFF;
            if (b == 0) return true;
            if (b < 0x09 || (b > 0x0D && b < 0x20)) control++;
        }
        return control > check * 0.15;
    }

    private String normalizeCell(String value) {
        if (value == null) return "";
        return value.replaceAll("[\\r\\n]+", " ").replace("|", "\\|").trim();
    }

    private String normalizeText(String s) {
        if (s == null) return "";
        return s.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n').trim();
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private record PdfImagePlacement(BufferedImage image, int width, int height, double[] bbox) {}
    public record CompressedImage(byte[] bytes, int width, int height) {}
    public record PageText(int pageNum, String text) {}
    public record ExtractedTable(int pageNum, String caption, String markdown) {}
    public record ExtractedVisual(
            int pageNum, double[] bbox, String caption, String surroundingText,
            byte[] jpegBytes, String mimeType, int width, int height, boolean requiresPageOcr
    ) {}
    public record FastExtractResult(
            String fullText, List<PageText> pageTexts, List<ExtractedTable> tables,
            int pageCount, boolean isScanned, boolean hasVisualElements
    ) {}
    public record DeepLayoutResult(
            List<PageText> pageTexts, List<ExtractedTable> tables, List<ExtractedVisual> visuals,
            int pageCount, boolean isScanned
    ) {}
    public record ChunkCandidate(String chunkId, int pageNum, String content) {}
    public record MediaRefCandidate(String mediaId, int pageNum, String mediaType, String caption) {}
    public record ChunkMediaLinkCandidate(String chunkId, String mediaId, String linkType) {}
}
