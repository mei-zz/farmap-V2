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
import org.apache.pdfbox.text.TextPosition;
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
import java.util.Comparator;
import java.util.HashSet;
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
    private static final Pattern FIGURE_CAPTION_PATTERN = Pattern.compile(
            "^(?:图|附图|Fig\\.?|Figure)\\s*[0-9]+(?:[.\\-][0-9]+)*\\s*[:：.\\-—\\s].*|"
                    + "^(?:图|附图|Fig\\.?|Figure)\\s*[0-9]+(?:[.\\-][0-9]+)*$|"
                    + "^(?:图|附图)\\s*[:：]\\s*\\S.*",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern FIGURE_INLINE_CAPTION_PATTERN = Pattern.compile(
            "((?:图|附图|Fig\\.?|Figure)\\s*[0-9]*(?:[.\\-][0-9]+)*\\s*[:：]\\s*[^\\n]{2,80})",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern FIGURE_SPLIT_BOUNDARY = Pattern.compile(
            "(?=(?:图|附图|Fig\\.?|Figure)\\s*[0-9]*(?:[.\\-][0-9]+)*\\s*[:：])",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern TABLE_CAPTION_PATTERN = Pattern.compile(
            "^(?:表|附表|Table)\\s*[0-9]*(?:[.\\-][0-9]+)*\\s*(?:[:：.\\-—\\s].*|$)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern VISUAL_HINT_LINE_PATTERN = Pattern.compile(
            ".*(?:折线图|柱状图|条形图|饼图|趋势图|曲线图|统计图|走势图|流程图|架构图|示意图|轮换图|实拍图|症状图|对比图|chart|graph|diagram|figure|plot|trend).*",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CONTROL_CHARS_PATTERN = Pattern.compile("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F\\uFFFD]+");
    private static final Pattern ORPHAN_AGRI_UNIT_PATTERN = Pattern.compile(
            "(?<![0-9０-９一二三四五六七八九十百千万\\.~～\\-])(?:倍液|kg/亩|g/亩|mL/亩|ml/亩|kg/株|公斤/株|mg/L)"
                    + "|(?:[|\\s](?:倍液|天|日|mm|℃|%)[|\\s])"
                    + "|(?:^|\\n)\\s*(?:图|表)\\s*[：:]",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern NUL_BEFORE_UNIT_PATTERN = Pattern.compile(
            "[\\u0000\\uFFFD]\\s*(?:倍液|天|日|kg|g/亩|ml|mL|mg/L|%|mm|℃|[：:])",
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
                Set<Integer> corruptedPages = new java.util.LinkedHashSet<>();
                StringBuilder all = new StringBuilder();
                int readableChars = 0;
                for (int p = 1; p <= pages; p++) {
                    stripper.setStartPage(p);
                    stripper.setEndPage(p);
                    String rawPage = stripper.getText(doc);
                    if (hasCorruptedFontGlyphs(rawPage)) {
                        corruptedPages.add(p);
                    }
                    String txt = normalizeText(rawPage);
                    pageTexts.add(new PageText(p, txt));
                    readableChars += txt.replaceAll("\\s+", "").length();
                    if (!txt.isEmpty()) {
                        if (all.length() > 0) all.append("\n\n");
                        all.append(txt);
                    }
                }
                boolean isScanned = pages > 0 && (readableChars < Math.max(40, pages * 20));
                List<ExtractedTable> pdfTables = isScanned ? List.of() : extractPdfTables(doc, pageTexts);
                boolean hasImages = isScanned || !corruptedPages.isEmpty() || hasPdfImages(doc) || !pdfTables.isEmpty();
                return new FastExtractResult(all.toString(), pageTexts, pdfTables, Math.max(1, pages), isScanned, hasImages, corruptedPages);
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
                        List<PositionedLine> positionedLines = extractPdfPositionedLines(doc, pageNum);
                        Set<String> usedCaptions = new HashSet<>();
                        int pageImgSeq = 0;
                        for (PdfImagePlacement img : embedded) {
                            if (visuals.size() >= cap) break;
                            if (img.width < MIN_EMBEDDED_IMAGE_PX || img.height < MIN_EMBEDDED_IMAGE_PX) continue;
                            CompressedImage comp = compressBufferedImage(img.image, MAX_IMAGE_LONG_EDGE);
                            if (comp == null) continue;
                            pageImgSeq++;
                            String caption = matchNearestPdfFigureCaption(positionedLines, pageText, img.bbox, usedCaptions, visuals.size() + 1, pageNum, pageImgSeq);
                            usedCaptions.add(caption);
                            String localContext = buildPdfNearbyContext(positionedLines, img.bbox, pageText);
                            visuals.add(new ExtractedVisual(
                                    pageNum, img.bbox, caption, truncate(localContext, 600),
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
                                        : guessFigureCaptionFromText(pageText, Set.of(), visuals.size() + 1);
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
            return new DeepLayoutResult(fast.pageTexts(), fast.tables(), visuals, fast.pageCount(), fast.isScanned(), fast.corruptedPages());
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
                            String caption = isFigureCaptionLine(nextText) ? truncate(nextText, 120)
                                    : isFigureCaptionLine(prevText) ? truncate(prevText, 120)
                                    : (pic.getDescription() != null && !pic.getDescription().isBlank() && !TABLE_CAPTION_PATTERN.matcher(pic.getDescription().trim()).matches()
                                        ? truncate(pic.getDescription().trim(), 120)
                                        : (!nextText.isBlank() && nextText.length() <= 60 && !TABLE_CAPTION_PATTERN.matcher(nextText).matches()
                                            ? nextText : "图 " + (visuals.size() + 1)));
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
                    List<PositionedLine> slideLines = extractPptxSlideLines(slide, sw, sh);
                    Set<String> usedSlideCaptions = new HashSet<>();
                    List<XSLFPictureShape> slidePictures = new ArrayList<>();
                    collectPptxPictures(slide.getShapes(), slidePictures);
                    for (XSLFPictureShape pic : slidePictures) {
                        if (visuals.size() >= cap) break;
                        if (pic.getPictureData() == null) continue;
                        CompressedImage comp = compressToMaxEdge(pic.getPictureData().getData(), MAX_IMAGE_LONG_EDGE);
                        if (comp == null || comp.width() < MIN_EMBEDDED_IMAGE_PX || comp.height() < MIN_EMBEDDED_IMAGE_PX) continue;
                        Rectangle2D anchor = pic.getAnchor();
                        double[] bbox = anchor == null ? new double[]{0, 0, 1, 1} : new double[]{
                                clamp01(anchor.getX() / sw),
                                clamp01(anchor.getY() / sh),
                                clamp01((anchor.getX() + anchor.getWidth()) / sw),
                                clamp01((anchor.getY() + anchor.getHeight()) / sh)
                        };
                        String shapeHint = sanitizeControlChars(pic.getShapeName());
                        String caption = matchNearestPptxFigureCaption(slideLines, slideText, shapeHint, bbox, usedSlideCaptions, visuals.size() + 1);
                        usedSlideCaptions.add(caption);
                        String nearbyText = buildPptxNearbyContext(slideLines, bbox);
                        visuals.add(new ExtractedVisual(
                                slideNum, bbox, caption, truncate(nearbyText, 600),
                                comp.bytes(), "image/jpeg", comp.width(), comp.height(), false
                        ));
                    }
                }
            }
            return new DeepLayoutResult(fast.pageTexts(), fast.tables(), visuals, fast.pageCount(), fast.isScanned(), fast.corruptedPages());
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

    private boolean isFigureCaptionLine(String line) {
        if (line == null || line.isBlank()) return false;
        String t = line.trim();
        if (TABLE_CAPTION_PATTERN.matcher(t).matches()) return false;
        return FIGURE_CAPTION_PATTERN.matcher(t).matches();
    }

    private String guessFigureCaptionFromText(String pageText, Set<String> usedCaptions, int index) {
        if (pageText == null || pageText.isBlank()) return "图 " + index;
        for (String line : pageText.split("\\n")) {
            String trimmed = line.trim();
            if (isFigureCaptionLine(trimmed) && !usedCaptions.contains(trimmed)) {
                return truncate(trimmed, 120);
            }
        }
        Matcher inline = FIGURE_INLINE_CAPTION_PATTERN.matcher(pageText);
        while (inline.find()) {
            String cand = inline.group(1).trim();
            if (!usedCaptions.contains(cand)) return truncate(cand, 120);
        }
        for (String line : pageText.split("\\n")) {
            String trimmed = line.trim();
            if (trimmed.length() >= 4 && trimmed.length() <= 68
                    && !TABLE_CAPTION_PATTERN.matcher(trimmed).matches()
                    && VISUAL_HINT_LINE_PATTERN.matcher(trimmed).matches()
                    && !usedCaptions.contains(trimmed)) {
                return truncate(trimmed, 120);
            }
        }
        return "图 " + index;
    }

    /**
     * 2D spatial figure caption matcher for PDF pages (N3 fix):
     * Splits side-by-side captions on the same Y row by cell X-bounds and "图N：" boundaries,
     * then pairs each image to the nearest caption by 2D (horizontal overlap + vertical distance).
     */
    private String matchNearestPdfFigureCaption(List<PositionedLine> lines, String pageText, double[] bbox,
                                                Set<String> usedCaptions, int globalIndex, int pageNum, int pageImgSeq) {
        double imgLeft = bbox != null && bbox.length >= 4 ? bbox[0] : 0.0;
        double imgTop = bbox != null && bbox.length >= 4 ? bbox[1] : 0.0;
        double imgRight = bbox != null && bbox.length >= 4 ? bbox[2] : 1.0;
        double imgBottom = bbox != null && bbox.length >= 4 ? bbox[3] : 1.0;
        double imgCx = (imgLeft + imgRight) * 0.5;

        List<CaptionSegment> segments = extractCaptionSegments(lines);

        String bestCaption = null;
        double bestScore = Double.MAX_VALUE;
        for (CaptionSegment seg : segments) {
            String txt = seg.text().trim();
            if (txt.isEmpty() || usedCaptions.contains(txt)) continue;
            if (!isFigureCaptionLine(txt)) continue;
            double dy = seg.yNorm() >= imgBottom - 0.025
                    ? Math.abs(seg.yNorm() - imgBottom)
                    : (seg.yNorm() <= imgTop + 0.025 ? Math.abs(imgTop - seg.yNorm()) + 0.015 : Math.abs(seg.yNorm() - imgBottom) + 0.035);
            double segCx = (seg.x0Norm() + seg.x1Norm()) * 0.5;
            boolean xOverlap = seg.x1Norm() >= (imgLeft - 0.04) && seg.x0Norm() <= (imgRight + 0.04);
            double dxPenalty = xOverlap ? Math.abs(segCx - imgCx) * 0.55 : (Math.abs(segCx - imgCx) * 2.8 + 0.28);
            double score = dy + dxPenalty;
            if (score < bestScore) {
                bestScore = score;
                bestCaption = truncate(txt, 120);
            }
        }
        if (bestCaption != null) return bestCaption;

        // Second pass: non-table visual hint segment directly adjacent to image in 2D
        double bestHintScore = 0.36;
        for (CaptionSegment seg : segments) {
            String txt = seg.text().trim();
            if (txt.length() < 4 || txt.length() > 75 || usedCaptions.contains(txt)) continue;
            if (TABLE_CAPTION_PATTERN.matcher(txt).matches() || txt.startsWith("|")) continue;
            if (!VISUAL_HINT_LINE_PATTERN.matcher(txt).matches()) continue;
            double dy = Math.min(Math.abs(seg.yNorm() - imgBottom), Math.abs(seg.yNorm() - imgTop));
            double segCx = (seg.x0Norm() + seg.x1Norm()) * 0.5;
            boolean xOverlap = seg.x1Norm() >= (imgLeft - 0.06) && seg.x0Norm() <= (imgRight + 0.06);
            double score = dy + (xOverlap ? Math.abs(segCx - imgCx) * 0.6 : Math.abs(segCx - imgCx) * 2.5 + 0.25);
            if (score < bestHintScore) {
                bestHintScore = score;
                bestCaption = truncate(txt, 120);
            }
        }
        if (bestCaption != null) return bestCaption;

        String fallback = guessFigureCaptionFromText(pageText, usedCaptions, globalIndex);
        return !fallback.isBlank() ? fallback : ("第 " + pageNum + " 页配图 " + pageImgSeq);
    }

    /**
     * Splits same-Y rows into distinct horizontal caption segments by both cell coordinates
     * and explicit inline caption boundaries ("图1：" / "图：" / "Fig. 2:").
     */
    private List<CaptionSegment> extractCaptionSegments(List<PositionedLine> lines) {
        List<CaptionSegment> out = new ArrayList<>();
        if (lines == null) return out;
        for (PositionedLine l : lines) {
            if (l.positionedCells() != null && !l.positionedCells().isEmpty()) {
                for (PositionedCell cell : l.positionedCells()) {
                    splitCellIntoCaptionSegments(l.yNorm(), cell.x0Norm(), cell.x1Norm(), cell.text(), out);
                }
            } else {
                splitCellIntoCaptionSegments(l.yNorm(), l.x0Norm(), l.x1Norm(), l.text(), out);
            }
        }
        return out;
    }

    private void splitCellIntoCaptionSegments(double yNorm, double x0Norm, double x1Norm, String rawText,
                                              List<CaptionSegment> out) {
        if (rawText == null || rawText.isBlank()) return;
        String clean = rawText.trim();
        String[] parts = FIGURE_SPLIT_BOUNDARY.split(clean);
        if (parts.length <= 1) {
            out.add(new CaptionSegment(yNorm, x0Norm, x1Norm, clean));
            return;
        }
        int totalLen = Math.max(1, clean.length());
        double span = Math.max(0.05, x1Norm - x0Norm);
        int cursor = 0;
        for (String p : parts) {
            String trimmed = p.trim();
            if (!trimmed.isEmpty()) {
                int start = clean.indexOf(trimmed, cursor);
                if (start < 0) start = cursor;
                int end = start + trimmed.length();
                double sx0 = clamp01(x0Norm + span * ((double) start / totalLen));
                double sx1 = clamp01(x0Norm + span * ((double) end / totalLen));
                out.add(new CaptionSegment(yNorm, sx0, sx1, trimmed));
                cursor = end;
            }
        }
    }

    /**
     * Builds clean, column-local non-table surrounding context for an image (N3 fix):
     * strips multi-column table rows and unrelated side-by-side captions so table prose
     * never contaminates photo/chart card descriptions.
     */
    private String buildPdfNearbyContext(List<PositionedLine> lines, double[] bbox, String pageText) {
        if (lines == null || lines.isEmpty() || bbox == null || bbox.length < 4) return "";
        double imgLeft = bbox[0];
        double imgRight = bbox[2];
        double imgCx = (imgLeft + imgRight) * 0.5;
        double minY = Math.max(0.0, bbox[1] - 0.14);
        double maxY = Math.min(1.0, bbox[3] + 0.14);

        StringBuilder sb = new StringBuilder();
        for (PositionedLine l : lines) {
            if (l.yNorm() < minY || l.yNorm() > maxY) continue;
            if (l.cells().size() >= 3) continue;
            String t = l.text().trim();
            if (t.isEmpty() || TABLE_CAPTION_PATTERN.matcher(t).matches() || t.startsWith("|")) continue;

            List<CaptionSegment> rowSegs = new ArrayList<>();
            if (l.positionedCells() != null && !l.positionedCells().isEmpty()) {
                for (PositionedCell c : l.positionedCells()) {
                    splitCellIntoCaptionSegments(l.yNorm(), c.x0Norm(), c.x1Norm(), c.text(), rowSegs);
                }
            } else {
                splitCellIntoCaptionSegments(l.yNorm(), l.x0Norm(), l.x1Norm(), t, rowSegs);
            }
            for (CaptionSegment seg : rowSegs) {
                double segCx = (seg.x0Norm() + seg.x1Norm()) * 0.5;
                boolean wideSpan = (seg.x1Norm() - seg.x0Norm()) >= 0.55;
                boolean xOverlap = seg.x1Norm() >= (imgLeft - 0.06) && seg.x0Norm() <= (imgRight + 0.06);
                if (wideSpan || xOverlap || Math.abs(segCx - imgCx) <= 0.25) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(seg.text());
                }
            }
        }
        return sb.toString().trim();
    }

    private void collectPptxPictures(List<XSLFShape> shapes, List<XSLFPictureShape> out) {
        if (shapes == null) return;
        for (XSLFShape shape : shapes) {
            if (shape instanceof XSLFPictureShape pic) {
                out.add(pic);
            } else if (shape instanceof org.apache.poi.xslf.usermodel.XSLFGroupShape grp) {
                collectPptxPictures(grp.getShapes(), out);
            }
        }
    }

    private List<PositionedLine> extractPptxSlideLines(XSLFSlide slide, double slideWidth, double slideHeight) {
        List<PositionedLine> lines = new ArrayList<>();
        collectPptxTextLines(slide.getShapes(), Math.max(1.0, slideWidth), Math.max(1.0, slideHeight), lines);
        lines.sort(Comparator.comparingDouble(PositionedLine::yNorm));
        return lines;
    }

    private void collectPptxTextLines(List<XSLFShape> shapes, double sw, double sh, List<PositionedLine> lines) {
        if (shapes == null) return;
        for (XSLFShape shape : shapes) {
            if (shape instanceof org.apache.poi.xslf.usermodel.XSLFGroupShape grp) {
                collectPptxTextLines(grp.getShapes(), sw, sh, lines);
                continue;
            }
            if (shape instanceof XSLFTextShape ts) {
                String txt = normalizeText(ts.getText());
                if (txt.isBlank()) continue;
                Rectangle2D a = ts.getAnchor();
                double x0 = a == null ? 0.0 : clamp01(a.getX() / sw);
                double x1 = a == null ? 1.0 : clamp01((a.getX() + a.getWidth()) / sw);
                double yTop = a == null ? 0.5 : clamp01(a.getY() / sh);
                double yH = a == null ? 0.05 : clamp01(a.getHeight() / sh);
                String[] rawLines = txt.split("\\n");
                int n = Math.max(1, rawLines.length);
                for (int idx = 0; idx < rawLines.length; idx++) {
                    String t = rawLines[idx].trim();
                    if (!t.isEmpty()) {
                        double yNorm = clamp01(yTop + yH * ((idx + 0.5) / n));
                        lines.add(new PositionedLine(yNorm, x0, x1, t, List.of(t),
                                List.of(new PositionedCell(x0, x1, t))));
                    }
                }
            }
        }
    }

    private String matchNearestPptxFigureCaption(List<PositionedLine> slideLines, String slideText, String shapeHint,
                                                 double[] bbox, Set<String> usedCaptions, int index) {
        double imgLeft = bbox != null && bbox.length >= 4 ? bbox[0] : 0.0;
        double imgTop = bbox != null && bbox.length >= 4 ? bbox[1] : 0.0;
        double imgRight = bbox != null && bbox.length >= 4 ? bbox[2] : 1.0;
        double imgBottom = bbox != null && bbox.length >= 4 ? bbox[3] : 1.0;
        double imgCx = (imgLeft + imgRight) * 0.5;

        List<CaptionSegment> segments = extractCaptionSegments(slideLines);

        // 1. Explicit figure caption ("图1：..." / "Fig 2: ...") nearest in 2D
        String best = null;
        double bestScore = Double.MAX_VALUE;
        for (CaptionSegment seg : segments) {
            String t = seg.text().trim();
            if (t.isEmpty() || usedCaptions.contains(t) || TABLE_CAPTION_PATTERN.matcher(t).matches()) continue;
            if (isFigureCaptionLine(t)) {
                double dy = Math.min(Math.abs(seg.yNorm() - imgBottom), Math.abs(seg.yNorm() - imgTop));
                double segCx = (seg.x0Norm() + seg.x1Norm()) * 0.5;
                boolean xOverlap = seg.x1Norm() >= (imgLeft - 0.06) && seg.x0Norm() <= (imgRight + 0.06);
                double score = dy + (xOverlap ? Math.abs(segCx - imgCx) * 0.6 : Math.abs(segCx - imgCx) * 2.2 + 0.2);
                if (score < bestScore) { bestScore = score; best = truncate(t, 120); }
            }
        }
        if (best != null) return best;

        // 2. Visual hint line (chart/diagram/photo cues) from ANY textbox on the slide —
        //    including chart clauses inside mixed titles like "表1：... 与 降雨量折线图"
        bestScore = Double.MAX_VALUE;
        for (CaptionSegment seg : segments) {
            String t = seg.text().trim();
            if (t.length() < 4 || t.length() > 90 || usedCaptions.contains(t)) continue;
            if (VISUAL_HINT_LINE_PATTERN.matcher(t).matches()) {
                String candidate = t;
                if (TABLE_CAPTION_PATTERN.matcher(t).matches()) {
                    String[] clauses = t.split("[，,、与和及/\\|]+");
                    candidate = null;
                    for (String c : clauses) {
                        String ct = c.trim();
                        if (!ct.isEmpty() && !TABLE_CAPTION_PATTERN.matcher(ct).matches()
                                && VISUAL_HINT_LINE_PATTERN.matcher(ct).matches()) {
                            candidate = ct;
                            break;
                        }
                    }
                    if (candidate == null) continue;
                }
                double dy = Math.min(Math.abs(seg.yNorm() - imgBottom), Math.abs(seg.yNorm() - imgTop));
                double segCx = (seg.x0Norm() + seg.x1Norm()) * 0.5;
                double score = dy + Math.abs(segCx - imgCx) * 0.9;
                if (score < bestScore) { bestScore = score; best = truncate(candidate, 120); }
            }
        }
        if (best != null) return best;

        // 3. Descriptive picture shape name / alt text (ignoring generic "Picture 1" / "图片 2")
        if (shapeHint != null && shapeHint.length() >= 4
                && !shapeHint.matches("(?i)^(?:picture|image|graphic|图片|图像|对象)\\s*\\d*$")
                && !usedCaptions.contains(shapeHint)) {
            return truncate(shapeHint, 120);
        }

        // 4. Nearest short non-table textbox label adjacent to the image
        bestScore = 0.45;
        for (CaptionSegment seg : segments) {
            String t = seg.text().trim();
            if (t.length() < 3 || t.length() > 55 || usedCaptions.contains(t)) continue;
            if (TABLE_CAPTION_PATTERN.matcher(t).matches() || t.startsWith("|")) continue;
            double dy = Math.min(Math.abs(seg.yNorm() - imgBottom), Math.abs(seg.yNorm() - imgTop));
            double segCx = (seg.x0Norm() + seg.x1Norm()) * 0.5;
            double score = dy + Math.abs(segCx - imgCx) * 0.8;
            if (score < bestScore) { bestScore = score; best = truncate(t, 120); }
        }
        return best != null ? best : guessFigureCaptionFromText(slideText, usedCaptions, index);
    }

    private String buildPptxNearbyContext(List<PositionedLine> slideLines, double[] bbox) {
        if (slideLines == null || slideLines.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (PositionedLine l : slideLines) {
            String t = l.text().trim();
            if (t.isEmpty() || t.startsWith("|")) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(t);
        }
        return sb.toString().trim();
    }

    /**
     * Coordinate-clustering PDF table extractor (PDFBox TextPosition spans) with
     * cross-page header continuation merging. Keeps each table intact as Markdown.
     */
    private List<ExtractedTable> extractPdfTables(PDDocument doc, List<PageText> pageTexts) {
        List<RawPdfTable> rawTables = new ArrayList<>();
        int pages = doc.getNumberOfPages();
        int tableSeq = 0;

        for (int p = 1; p <= pages; p++) {
            List<PositionedLine> lines = extractPdfPositionedLines(doc, p);
            if (lines.isEmpty()) continue;

            // Detect contiguous blocks of lines having >= 2 horizontally separated columns
            List<List<String>> blockRows = new ArrayList<>();
            String pendingCaption = null;
            int blockStartIdx = -1;

            for (int i = 0; i < lines.size(); i++) {
                PositionedLine line = lines.get(i);
                String full = line.text().trim();
                if (TABLE_CAPTION_PATTERN.matcher(full).matches() && line.cells().size() <= 2) {
                    if (blockRows.size() >= 2) {
                        tableSeq++;
                        rawTables.add(new RawPdfTable(p, pendingCaption != null ? pendingCaption : ("表 " + tableSeq),
                                new ArrayList<>(blockRows), blockStartIdx <= 2));
                        blockRows.clear();
                    }
                    pendingCaption = truncate(full, 120);
                    continue;
                }
                List<String> cells = line.cells();
                if (cells.size() >= 2) {
                    if (blockRows.isEmpty()) blockStartIdx = i;
                    blockRows.add(cells);
                } else {
                    if (blockRows.size() >= 2) {
                        tableSeq++;
                        rawTables.add(new RawPdfTable(p, pendingCaption != null ? pendingCaption : ("表 " + tableSeq),
                                new ArrayList<>(blockRows), blockStartIdx <= 2));
                        pendingCaption = null;
                    }
                    blockRows.clear();
                }
            }
            if (blockRows.size() >= 2) {
                tableSeq++;
                rawTables.add(new RawPdfTable(p, pendingCaption != null ? pendingCaption : ("表 " + tableSeq),
                        new ArrayList<>(blockRows), blockStartIdx <= 2));
            }
        }

        // Fallback: text-aligned / pipe-delimited tables if coordinate clustering found none
        if (rawTables.isEmpty() && pageTexts != null) {
            for (PageText pt : pageTexts) {
                List<ExtractedTable> md = extractMarkdownTables(pt.text(), pt.pageNum());
                if (!md.isEmpty()) return md;
            }
            return List.of();
        }

        // Cross-page table header continuation merge
        List<RawPdfTable> merged = new ArrayList<>();
        for (RawPdfTable tbl : rawTables) {
            if (!merged.isEmpty()) {
                RawPdfTable prev = merged.get(merged.size() - 1);
                int prevCols = prev.rows().get(0).size();
                int curCols = tbl.rows().get(0).size();
                boolean adjacentPage = tbl.pageNum() == prev.pageNum() + 1 && tbl.startsNearTop();
                boolean sameHeader = prevCols == curCols && prev.rows().get(0).equals(tbl.rows().get(0));
                if (adjacentPage && sameHeader && tbl.rows().size() >= 2) {
                    prev.rows().addAll(tbl.rows().subList(1, tbl.rows().size()));
                    continue;
                }
            }
            merged.add(tbl);
        }

        List<ExtractedTable> out = new ArrayList<>();
        for (RawPdfTable tbl : merged) {
            List<List<String>> cleaned = alignTableColumns(tbl.rows());
            if (cleaned.size() >= 2 && cleaned.get(0).size() >= 2) {
                String md = rowsToMarkdown(cleaned);
                if (!md.isBlank()) {
                    out.add(new ExtractedTable(tbl.pageNum(), tbl.caption(), md));
                }
            }
        }
        return out;
    }

    private List<List<String>> alignTableColumns(List<List<String>> rows) {
        if (rows.isEmpty()) return List.of();
        // Find modal column count (>=2) to filter stray 1-cell noise
        Map<Integer, Integer> counts = new LinkedHashMap<>();
        for (List<String> r : rows) {
            counts.merge(r.size(), 1, Integer::sum);
        }
        int targetCols = counts.entrySet().stream()
                .filter(e -> e.getKey() >= 2)
                .max(Map.Entry.<Integer, Integer>comparingByValue().thenComparingInt(Map.Entry::getKey))
                .map(Map.Entry::getKey).orElse(0);
        if (targetCols < 2) return List.of();

        List<List<String>> normalized = new ArrayList<>();
        for (List<String> r : rows) {
            if (r.size() < 2) continue;
            List<String> row = new ArrayList<>(targetCols);
            for (int c = 0; c < targetCols; c++) {
                row.add(c < r.size() ? normalizeCell(r.get(c)) : "");
            }
            if (r.size() > targetCols) {
                StringBuilder extra = new StringBuilder(row.get(targetCols - 1));
                for (int c = targetCols; c < r.size(); c++) {
                    if (extra.length() > 0) extra.append(' ');
                    extra.append(normalizeCell(r.get(c)));
                }
                row.set(targetCols - 1, extra.toString().trim());
            }
            normalized.add(row);
        }
        return normalized;
    }

    private List<PositionedLine> extractPdfPositionedLines(PDDocument doc, int pageNum) {
        List<TextSpan> spans = new ArrayList<>();
        PDRectangle mediaBox = doc.getPage(pageNum - 1).getMediaBox();
        double pageWidth = Math.max(1.0, mediaBox.getWidth());
        double pageHeight = Math.max(1.0, mediaBox.getHeight());
        try {
            PDFTextStripper stripper = new PDFTextStripper() {
                @Override
                protected void writeString(String text, List<TextPosition> textPositions) throws IOException {
                    if (text == null || text.isBlank() || textPositions == null || textPositions.isEmpty()) return;
                    StringBuilder run = new StringBuilder();
                    float runStartX = -1f;
                    float prevEndX = -1f;
                    float runY = 0f;
                    float avgCharW = 8f;
                    for (TextPosition tp : textPositions) {
                        String u = sanitizeControlChars(tp.getUnicode());
                        if (u.isEmpty()) continue;
                        float x = tp.getXDirAdj();
                        float w = Math.max(1f, tp.getWidthDirAdj());
                        float y = tp.getYDirAdj();
                        float cw = Math.max(4f, tp.getFontSizeInPt() * 0.55f);
                        if (runStartX >= 0 && (x - prevEndX) > Math.max(14f, cw * 2.2f)) {
                            String chunk = run.toString().trim();
                            if (!chunk.isEmpty()) spans.add(new TextSpan(runStartX, prevEndX, runY, chunk, avgCharW));
                            run.setLength(0);
                            runStartX = x;
                            runY = y;
                            avgCharW = cw;
                        } else if (runStartX < 0) {
                            runStartX = x;
                            runY = y;
                            avgCharW = cw;
                        }
                        run.append(u);
                        prevEndX = x + w;
                    }
                    String tail = run.toString().trim();
                    if (!tail.isEmpty() && runStartX >= 0) {
                        spans.add(new TextSpan(runStartX, prevEndX, runY, tail, avgCharW));
                    }
                }
            };
            stripper.setSortByPosition(true);
            stripper.setStartPage(pageNum);
            stripper.setEndPage(pageNum);
            stripper.getText(doc);
        } catch (Exception ex) {
            log.debug("extractPdfPositionedLines p{} skipped: {}", pageNum, ex.getMessage());
            return List.of();
        }
        if (spans.isEmpty()) return List.of();

        spans.sort(Comparator.comparingDouble(TextSpan::y).thenComparingDouble(TextSpan::x0));
        List<List<TextSpan>> rows = new ArrayList<>();
        for (TextSpan s : spans) {
            if (rows.isEmpty()) {
                List<TextSpan> r = new ArrayList<>();
                r.add(s);
                rows.add(r);
            } else {
                List<TextSpan> last = rows.get(rows.size() - 1);
                double rowY = last.get(0).y();
                if (Math.abs(s.y() - rowY) <= 4.8) {
                    last.add(s);
                } else {
                    List<TextSpan> r = new ArrayList<>();
                    r.add(s);
                    rows.add(r);
                }
            }
        }

        List<PositionedLine> lines = new ArrayList<>();
        for (List<TextSpan> r : rows) {
            r.sort(Comparator.comparingDouble(TextSpan::x0));
            List<PositionedCell> posCells = new ArrayList<>();
            StringBuilder currentCell = new StringBuilder();
            double cellStartX = -1;
            double prevEnd = -1;
            double charW = 7.0;
            for (TextSpan s : r) {
                if (prevEnd < 0) {
                    cellStartX = s.x0();
                    currentCell.append(s.text());
                } else {
                    double gap = s.x0() - prevEnd;
                    if (gap > Math.max(14.0, charW * 2.2)) {
                        String ct = currentCell.toString().trim();
                        if (!ct.isEmpty()) {
                            posCells.add(new PositionedCell(clamp01(cellStartX / pageWidth), clamp01(prevEnd / pageWidth), ct));
                        }
                        currentCell.setLength(0);
                        cellStartX = s.x0();
                        currentCell.append(s.text());
                    } else {
                        if (gap > charW * 0.45 && currentCell.length() > 0) currentCell.append(' ');
                        currentCell.append(s.text());
                    }
                }
                prevEnd = Math.max(prevEnd, s.x1());
                charW = Math.max(4.0, s.charWidth());
            }
            String lastCt = currentCell.toString().trim();
            if (!lastCt.isEmpty() && cellStartX >= 0) {
                posCells.add(new PositionedCell(clamp01(cellStartX / pageWidth), clamp01(prevEnd / pageWidth), lastCt));
            }
            if (posCells.isEmpty()) continue;
            List<String> nonEmptyCells = posCells.stream().map(PositionedCell::text).toList();
            String fullLine = String.join(" ", nonEmptyCells);
            double yNorm = clamp01(r.get(0).y() / pageHeight);
            double rowX0 = posCells.get(0).x0Norm();
            double rowX1 = posCells.get(posCells.size() - 1).x1Norm();
            lines.add(new PositionedLine(yNorm, rowX0, rowX1, fullLine, nonEmptyCells, posCells));
        }
        return lines;
    }

    /** Rasterizes a single 1-based PDF page to JPEG (<=1280px) for VLM/OCR recovery of corrupted font pages. */
    public CompressedImage renderPdfPage(byte[] pdfBytes, int pageNum, int dpi) {
        if (pdfBytes == null || pdfBytes.length == 0 || pageNum < 1) return null;
        try (PDDocument doc = PDDocument.load(new ByteArrayInputStream(pdfBytes))) {
            if (pageNum > doc.getNumberOfPages()) return null;
            PDFRenderer renderer = new PDFRenderer(doc);
            BufferedImage img = renderer.renderImageWithDPI(pageNum - 1, Math.max(120, Math.min(220, dpi)), ImageType.RGB);
            return compressBufferedImage(img, MAX_IMAGE_LONG_EDGE);
        } catch (Exception ex) {
            log.debug("renderPdfPage p{} failed: {}", pageNum, ex.getMessage());
            return null;
        }
    }

    /** Utility: converts a Markdown table string into a JSON {"columns":[...],"rows":[...]} string. */
    public static String markdownTableToStructuredJson(String markdown) {
        if (markdown == null || markdown.isBlank()) return null;
        String[] lines = markdown.trim().split("\\n");
        List<String> columns = new ArrayList<>();
        List<List<String>> rows = new ArrayList<>();
        for (String raw : lines) {
            String t = raw.trim();
            if (!t.startsWith("|")) continue;
            if (t.matches("^\\|[\\s:\\-|]+\\|$")) continue;
            String inner = t.substring(1, t.endsWith("|") ? t.length() - 1 : t.length());
            String[] parts = inner.split("\\|", -1);
            List<String> cells = new ArrayList<>();
            for (String p : parts) cells.add(p.trim());
            if (columns.isEmpty()) columns.addAll(cells);
            else rows.add(cells);
        }
        if (columns.isEmpty()) return null;
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(Map.of("columns", columns, "rows", rows));
        } catch (Exception ex) {
            return null;
        }
    }

    /** Public helper to parse Markdown pipe tables out of OCR/text output (N2 OCR table recovery). */
    public List<ExtractedTable> extractMarkdownTables(String text, int pageNum) {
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

    /**
     * N2 Font-Glyph Corruption Detector: detects PDF subset-font extraction where ASCII digits
     * map to \u0000 / \uFFFD (losing dosages like "1500倍液" -> "倍液", PHI "14天" -> "天").
     */
    public static boolean hasCorruptedFontGlyphs(String rawText) {
        if (rawText == null || rawText.isEmpty()) return false;
        int bad = 0;
        int nonWs = 0;
        for (int i = 0; i < rawText.length(); i++) {
            char c = rawText.charAt(i);
            if (c == '\u0000' || c == '\uFFFD') {
                bad++;
                nonWs++;
            } else if (!Character.isWhitespace(c)) {
                nonWs++;
            }
        }
        if (bad >= 3 || (nonWs > 0 && ((double) bad / nonWs) > 0.01)) {
            return true;
        }
        if (bad > 0 && NUL_BEFORE_UNIT_PATTERN.matcher(rawText).find()) {
            return true;
        }
        String sanitized = sanitizeControlChars(rawText);
        return ORPHAN_AGRI_UNIT_PATTERN.matcher(sanitized).find();
    }

    /** Strips NUL (\u0000) and non-printable control characters (\u0001-\u001F except \t/\n/\r) and U+FFFD. */
    public static String sanitizeControlChars(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        return CONTROL_CHARS_PATTERN.matcher(raw).replaceAll("");
    }

    private String normalizeCell(String value) {
        if (value == null) return "";
        return sanitizeControlChars(value).replaceAll("[\\r\\n]+", " ").replace("|", "\\|").trim();
    }

    private String normalizeText(String s) {
        if (s == null) return "";
        return sanitizeControlChars(s).replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n').trim();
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

    private record TextSpan(double x0, double x1, double y, String text, double charWidth) {}
    private record PositionedCell(double x0Norm, double x1Norm, String text) {}
    private record PositionedLine(double yNorm, double x0Norm, double x1Norm, String text,
                                  List<String> cells, List<PositionedCell> positionedCells) {}
    private record CaptionSegment(double yNorm, double x0Norm, double x1Norm, String text) {}
    private record RawPdfTable(int pageNum, String caption, List<List<String>> rows, boolean startsNearTop) {}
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
            int pageCount, boolean isScanned, boolean hasVisualElements, Set<Integer> corruptedPages
    ) {
        public FastExtractResult(String fullText, List<PageText> pageTexts, List<ExtractedTable> tables,
                                 int pageCount, boolean isScanned, boolean hasVisualElements) {
            this(fullText, pageTexts, tables, pageCount, isScanned, hasVisualElements, Set.of());
        }
    }
    public record DeepLayoutResult(
            List<PageText> pageTexts, List<ExtractedTable> tables, List<ExtractedVisual> visuals,
            int pageCount, boolean isScanned, Set<Integer> corruptedPages
    ) {
        public DeepLayoutResult(List<PageText> pageTexts, List<ExtractedTable> tables, List<ExtractedVisual> visuals,
                                int pageCount, boolean isScanned) {
            this(pageTexts, tables, visuals, pageCount, isScanned, Set.of());
        }
    }
    public record ChunkCandidate(String chunkId, int pageNum, String content) {}
    public record MediaRefCandidate(String mediaId, int pageNum, String mediaType, String caption) {}
    public record ChunkMediaLinkCandidate(String chunkId, String mediaId, String linkType) {}
}
