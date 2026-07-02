package com.accessibility;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

/**
 * Shared data model classes for the PDF remediation pipeline.
 */
public class PipelineModels {

    // not instantiated
    private PipelineModels() {}

    // ========================================================================
    // PipelinePaths
    // ========================================================================

    static class PipelinePaths {
        final Path inputPdf;
        final Path outputDir;
        final Path inspectionJson;
        final Path tagPlanJson;
        final Path injectedPdf;
        final Path altEnrichedPdf;
        final Path metadataPdf;
        final Path finalPdf;

        PipelinePaths(String inputPath) {
            this.inputPdf = Paths.get(inputPath).toAbsolutePath();
            String base = this.inputPdf.getFileName().toString().replaceFirst("\\.pdf$", "");
            Path projectRoot = findProjectRoot(this.inputPdf);
            this.outputDir = projectRoot.resolve("outputs").resolve(base + "_itext");
            this.inspectionJson = outputDir.resolve("01_inspection.json");
            this.tagPlanJson    = outputDir.resolve("02_tag_plan.json");
            this.injectedPdf    = outputDir.resolve("03_injected.pdf");
            this.altEnrichedPdf = outputDir.resolve("04_alt_enriched.pdf");
            this.metadataPdf    = outputDir.resolve("05_metadata.pdf");
            this.finalPdf       = outputDir.resolve("06_compliant.pdf");
        }

        void ensureDirs() throws IOException { Files.createDirectories(outputDir); }

        private static Path findProjectRoot(Path inputPdf) {
            Path p = inputPdf.getParent();
            while (p != null) {
                if (Files.isDirectory(p.resolve("python")) || Files.isDirectory(p.resolve("outputs"))) {
                    return p;
                }
                p = p.getParent();
            }
            return inputPdf.getParent();
        }
    }

    // ========================================================================
    // PlanItem
    // ========================================================================

    /** One entry in the tag plan. JSON-serialized between stage 2 and stage 3. */
    public static class PlanItem {
        public int page;
        public double[] bbox;     // [x0, y0, x1, y1] in PDF coords (bottom-up) — clipped visual bbox
        public String text = "";
        public String pdfTag = "P";
        public boolean isArtifact;
        public Integer level;
        public Double fontSize;
        public Integer readingOrder;   // 1-based position within page from Gemini reading order
        public boolean isExistingOnly; // true = existing tag, reading_order only, do not inject
        public double sortKey = Double.NaN; // fractional splice key for synthesized items; NaN = use list order
    }

    // ========================================================================
    // TaggedRegion
    // ========================================================================

    /** Region in the source PDF that already has a tag — used for cross-match. */
    static class TaggedRegion {
        Integer mcid;
        boolean isArtifact;
        double x0, y0, x1, y1;
    }

    // ========================================================================
    // OcrBlock
    // ========================================================================

    /** One block of OCR'd text from a scanned page. */
    static class OcrBlock {
        String tag  = "P";   // H1, H2, H3, H4, P, Li, Caption
        String text = "";
    }

    // ========================================================================
    // RenderTask
    // ========================================================================

    /** Bundles params needed to render a component and classify it via Gemini. */
    static class RenderTask {
        final int planIndex;
        final int page;
        final double[] bbox;
        final String text;
        final Double fontSize;
        final double bodyFs;
        final double pageW;
        final double pageH;
        RenderTask(int planIndex, int page, double[] bbox, String text, Double fontSize, double bodyFs, double pageW, double pageH) {
            this.planIndex = planIndex; this.page = page; this.bbox = bbox;
            this.text = text; this.fontSize = fontSize; this.bodyFs = bodyFs;
            this.pageW = pageW; this.pageH = pageH;
        }
    }

    // ========================================================================
    // FigureTask
    // ========================================================================

    /** Per-figure task bundle for Stage 4. */
    static class FigureTask {
        com.itextpdf.kernel.pdf.PdfDictionary structElem;
        Integer pageNum;
        double[] bbox;
        boolean needsAlt;
        boolean usedPageFallback;     // true when bbox came from full-page fallback
        java.util.Map<String, Object> result;   // {classification, alt_text, actual_text}
    }

    // ========================================================================
    // ComplianceCounts
    // ========================================================================

    /** Counters collected during Stage 6 compliance post-processing. */
    static class ComplianceCounts {
        int nestedFigures;
        int decorativeFigures;
        int headingsDemoted;
        int bookmarksAdded;
        int tabsFixed;
        int fontsEncodingFixed;
        boolean acroFormRemoved;
        int tablesFlattened;
        int annotationsTagged;
        int mergedPages;
        int artifactPagesFixed;
    }

    // ========================================================================
    // HeadingEntry
    // ========================================================================

    /** A heading entry: page + level + text, in reading order. */
    static class HeadingEntry {
        int page;
        int level;
        String text;
        HeadingEntry(int page, int level, String text) {
            this.page = page; this.level = level; this.text = text;
        }
    }
}
