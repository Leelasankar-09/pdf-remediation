package com.accessibility;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.itextpdf.io.source.PdfTokenizer;
import com.itextpdf.io.source.RandomAccessFileOrArray;
import com.itextpdf.io.source.RandomAccessSourceFactory;
import com.itextpdf.kernel.pdf.*;
import com.itextpdf.kernel.pdf.canvas.parser.util.PdfCanvasParser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.*;

/**
 * Evaluator — accuracy checker for the accessibility pipeline.
 *
 * Given a known-good accessible PDF as input:
 *   1. Strips all tagging from it (untagged version = ground-truth test input)
 *   2. Runs the full pipeline on the untagged version
 *   3. Inspects the original PDF to capture its ground-truth tag structure
 *   4. Compares pipeline output vs original across four dimensions:
 *        - Tag type accuracy  (H1, H2, P, Figure, L, LI counts)
 *        - Heading accuracy   (heading level distribution)
 *        - Page tagging score (struct elements recovered per page)
 *        - Figure alt text    (figures with real descriptions)
 *   5. Writes accuracy_report.json and prints a summary table
 *
 * Usage:
 *   mvn -q exec:java -Dexec.mainClass=com.accessibility.Evaluator \
 *       -Dexec.args="<path-to-accessible.pdf>"
 */
public class Evaluator {

    // Structural tag types we measure — these are what our pipeline injects.
    // Span, Link, TOCI etc. are deliberately excluded (we don't inject those).
    static final List<String> CORE_TAGS = Arrays.asList(
        "H1", "H2", "H3", "H4", "H5", "H6", "P", "Figure", "L", "LI", "Table"
    );

    static final String ALT_PLACEHOLDER_PREFIX = "Figure - alt text not generated";

    // =========================================================================
    // Entry point
    // =========================================================================

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: Evaluator <accessible-pdf>");
            System.exit(1);
        }
        Path originalPdf = Paths.get(args[0]).toAbsolutePath();
        if (!Files.exists(originalPdf)) {
            System.err.println("File not found: " + originalPdf);
            System.exit(1);
        }

        String base = originalPdf.getFileName().toString().replaceFirst("\\.pdf$", "");
        Path projectRoot = findProjectRoot(originalPdf);
        Path evalDir = projectRoot.resolve("outputs").resolve(base + "_eval");
        Files.createDirectories(evalDir);

        // ── Step 1: Create untagged version ──────────────────────────────────
        System.out.println("=== STEP 1: Untagging PDF ===");
        Path untaggedPdf = evalDir.resolve(base + "_untagged.pdf");
        untagPdf(originalPdf, untaggedPdf);
        System.out.println("  Untagged PDF: " + untaggedPdf);

        // ── Step 2: Run pipeline on untagged PDF ──────────────────────────────
        System.out.println("\n=== STEP 2: Running Pipeline on Untagged PDF ===");
        Remediator.main(new String[]{untaggedPdf.toString()});

        // ── Step 3: Inspect original to get ground-truth structure ────────────
        System.out.println("\n=== STEP 3: Inspecting Original PDF (Ground Truth) ===");
        Map<String, Object> origInspection = inspectOriginal(originalPdf);

        // ── Step 4: Inspect the final pipeline output (06_compliant.pdf) ────────
        // Stage 1 was run on the untagged input — we need to inspect the output.
        String untaggedBase = untaggedPdf.getFileName().toString().replaceFirst("\\.pdf$", "");
        Path pipelineDir    = projectRoot.resolve("outputs").resolve(untaggedBase + "_itext");
        Path pipelineOutputPdf = pipelineDir.resolve("06_compliant.pdf");

        System.out.println("\n=== STEP 3b: Inspecting Pipeline Output (06_compliant.pdf) ===");
        Map<String, Object> outputInspection = inspectOriginal(pipelineOutputPdf);

        // ── Step 5: Count figure alt text quality in the output PDF ───────────
        Map<String, Integer> figureAltStats = countFigureAltText(pipelineOutputPdf);

        // ── Step 6: Score and report ──────────────────────────────────────────
        System.out.println("\n=== STEP 4: Computing Accuracy Scores ===");
        Map<String, Object> report = computeScores(
            origInspection, outputInspection, figureAltStats, originalPdf, pipelineOutputPdf);

        Path reportPath = evalDir.resolve("accuracy_report.json");
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
          .writeValue(reportPath.toFile(), report);
        System.out.println("  Report: " + reportPath);
        printSummary(report);
    }

    // =========================================================================
    // Step 1: Untag a PDF
    // =========================================================================

    /**
     * Produces a fully-untagged copy of the PDF:
     *   - Removes /StructTreeRoot and /MarkInfo from catalog
     *   - Strips BDC / BMC / EMC / DP / MP operators from every page content stream
     *   - Removes /Properties resource dicts from pages (named MCID property maps)
     *   - Removes /Tabs from pages
     */
    static void untagPdf(Path input, Path output) throws IOException {
        try (PdfReader reader = new PdfReader(input.toString());
             PdfWriter writer = new PdfWriter(output.toString());
             PdfDocument doc  = new PdfDocument(reader, writer)) {

            PdfDictionary catalog = doc.getCatalog().getPdfObject();
            catalog.remove(PdfName.MarkInfo);
            catalog.remove(PdfName.StructTreeRoot);

            for (int i = 1; i <= doc.getNumberOfPages(); i++) {
                PdfPage page = doc.getPage(i);

                // Remove named MCID property dicts
                PdfDictionary res = page.getResources().getPdfObject();
                if (res != null) res.remove(PdfName.Properties);

                // Remove tab order marker
                page.getPdfObject().remove(PdfName.Tabs);

                // Rewrite content stream without marked-content operators
                byte[] stripped = stripMarkedContent(page.getContentBytes());
                page.put(PdfName.Contents, new PdfStream(stripped));
            }
        }
        System.out.printf("  Stripped /StructTreeRoot, /MarkInfo, BDC/EMC from content streams%n");
    }

    /**
     * Parses the content stream token by token and drops any instruction whose
     * operator is BDC, BMC, EMC, DP, or MP.  Everything else is written back
     * verbatim using iText's own PDF serialisation, so fonts, images, graphics
     * are completely untouched.
     */
    static byte[] stripMarkedContent(byte[] contentBytes) throws IOException {
        PdfTokenizer tokenizer = new PdfTokenizer(
            new RandomAccessFileOrArray(
                new RandomAccessSourceFactory().createSource(contentBytes)));
        PdfCanvasParser parser = new PdfCanvasParser(tokenizer);

        java.io.ByteArrayOutputStream javaOut = new java.io.ByteArrayOutputStream();
        PdfOutputStream pos = new PdfOutputStream(javaOut);

        List<PdfObject> operands = new ArrayList<>();
        while ((operands = parser.parse(operands)) != null && !operands.isEmpty()) {
            PdfLiteral operator = (PdfLiteral) operands.get(operands.size() - 1);
            String op = operator.toString();

            if ("BDC".equals(op) || "BMC".equals(op) || "EMC".equals(op)
                    || "DP".equals(op) || "MP".equals(op)) {
                continue; // discard operator + its operands
            }

            // Write operands separated by spaces, then the operator, then newline
            for (int i = 0; i < operands.size() - 1; i++) {
                pos.write(operands.get(i));
                pos.write((int) ' ');
            }
            pos.write(operator);
            pos.write((int) '\n');
        }

        return javaOut.toByteArray();
    }

    // =========================================================================
    // Step 3: Inspect original PDF using Stage 1 logic
    // =========================================================================

    @SuppressWarnings("unchecked")
    static Map<String, Object> inspectOriginal(Path originalPdf) throws IOException {
        // Reuse Stage 1 via PipelinePaths — writes to outputs/{base}_itext/01_inspection.json
        PipelineModels.PipelinePaths paths = new PipelineModels.PipelinePaths(originalPdf.toString());
        paths.ensureDirs();
        Stage1Inspect.stage1Inspect(paths);
        ObjectMapper om = new ObjectMapper();
        Map<String, Object> snap = om.readValue(paths.inspectionJson.toFile(), Map.class);
        System.out.println("  Struct elements: " + snap.get("totalStructElements"));
        System.out.println("  Tag type counts: " + snap.get("tagTypeCounts"));
        return snap;
    }

    // =========================================================================
    // Step 5: Count figure alt text quality in the output PDF
    // =========================================================================

    static Map<String, Integer> countFigureAltText(Path pdfPath) throws IOException {
        int total = 0, goodAlt = 0, decorative = 0, placeholder = 0;
        if (Files.exists(pdfPath)) {
            try (PdfDocument doc = new PdfDocument(new PdfReader(pdfPath.toString()))) {
                if (doc.isTagged() && doc.getStructTreeRoot() != null) {
                    int[] c = new int[4]; // [total, good, decorative, placeholder]
                    walkFigures(doc.getStructTreeRoot().getPdfObject(), c, 0);
                    total = c[0]; goodAlt = c[1]; decorative = c[2]; placeholder = c[3];
                }
            }
        }
        Map<String, Integer> m = new LinkedHashMap<>();
        m.put("total",       total);
        m.put("goodAlt",     goodAlt);
        m.put("decorative",  decorative);
        m.put("placeholder", placeholder);
        return m;
    }

    static void walkFigures(PdfObject obj, int[] counts, int depth) {
        if (depth > 100) return;
        if (obj instanceof PdfIndirectReference)
            obj = ((PdfIndirectReference) obj).getRefersTo(true);
        if (!(obj instanceof PdfDictionary)) return;
        PdfDictionary d = (PdfDictionary) obj;
        PdfName role = d.getAsName(PdfName.S);
        if (role != null && "Figure".equals(role.getValue())) {
            counts[0]++;
            PdfString altStr = d.getAsString(PdfName.Alt);
            if (altStr == null) {
                counts[3]++; // no alt at all → placeholder
            } else {
                String alt = altStr.toUnicodeString();
                if (alt.isEmpty()) {
                    counts[2]++; // empty alt → intentionally decorative
                } else if (alt.startsWith(ALT_PLACEHOLDER_PREFIX)) {
                    counts[3]++; // pipeline placeholder → needs review
                } else {
                    counts[1]++; // real description
                }
            }
        }
        PdfObject k = d.get(PdfName.K);
        if (k instanceof com.itextpdf.kernel.pdf.PdfArray) {
            com.itextpdf.kernel.pdf.PdfArray arr = (com.itextpdf.kernel.pdf.PdfArray) k;
            for (int i = 0; i < arr.size(); i++) walkFigures(arr.get(i), counts, depth + 1);
        } else if (k != null) {
            walkFigures(k, counts, depth + 1);
        }
    }

    // =========================================================================
    // Step 6: Compute accuracy scores
    // =========================================================================

    @SuppressWarnings("unchecked")
    static Map<String, Object> computeScores(
            Map<String, Object> orig,
            Map<String, Object> output,
            Map<String, Integer> figureAltStats,
            Path originalPdf,
            Path outputPdf) {

        Map<String, Object> origTags   = asTagMap(orig.get("tagTypeCounts"));
        Map<String, Object> outputTags = asTagMap(output.get("tagTypeCounts"));

        // ── 1. Tag type recall ────────────────────────────────────────────────
        // For each core tag, score = 1 - |orig - out| / max(orig, out)
        // Only count tags that exist in the original (we don't penalise for not
        // injecting Span/Link/TOCI which our pipeline never adds).
        // Special case: Figure — add NonStruct count to output Figure count because
        // decorative figures are correctly converted to NonStruct in Stage 6.
        int nonStructCount = toInt(outputTags.get("NonStruct"));
        Map<String, Object> tagDetail = new LinkedHashMap<>();
        double tagSum = 0; int tagCount = 0;
        for (String tag : CORE_TAGS) {
            int origN = toInt(origTags.get(tag));
            int outN  = toInt(outputTags.get(tag));
            if ("Figure".equals(tag)) outN += nonStructCount; // NonStruct = decorative figures = correct
            if (origN == 0 && outN == 0) continue;
            double score = origN == 0 ? 0.0
                : 1.0 - (double) Math.abs(origN - outN) / Math.max(origN, outN);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("original", origN);
            d.put("output",   outN);
            if ("Figure".equals(tag)) d.put("outputNote", "includes " + nonStructCount + " NonStruct (decorative)");
            d.put("score",    r2(score));
            tagDetail.put(tag, d);
            tagSum += score; tagCount++;
        }
        double tagTypeScore = tagCount > 0 ? tagSum / tagCount : 1.0;

        // ── 2. Heading level accuracy ─────────────────────────────────────────
        List<Map<String, Object>> origH   = asList(orig.get("headingOutline"));
        List<Map<String, Object>> outputH = asList(output.get("headingOutline"));
        Map<String, Object> headingDetail = new LinkedHashMap<>();
        double headingSum = 0; int headingCount = 0;
        for (int lvl = 1; lvl <= 6; lvl++) {
            final int lv = lvl;
            long origN = origH.stream().filter(h -> toInt(h.get("level")) == lv).count();
            long outN  = outputH.stream().filter(h -> toInt(h.get("level")) == lv).count();
            if (origN == 0 && outN == 0) continue;
            double score = origN == 0 ? 0.0
                : 1.0 - (double) Math.abs(origN - outN) / Math.max(origN, outN);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("original", origN);
            d.put("output",   outN);
            d.put("score",    r2(score));
            headingDetail.put("H" + lvl, d);
            headingSum += score; headingCount++;
        }
        double headingScore = headingCount > 0 ? headingSum / headingCount : 1.0;

        // ── 3. Page tagging coverage ──────────────────────────────────────────
        // Per page: min(1, output_struct / orig_struct)
        // Measures whether each page has at least as many struct elements as original.
        List<Map<String, Object>> origPages   = asList(orig.get("pageProfiles"));
        List<Map<String, Object>> outputPages = asList(output.get("pageProfiles"));
        Map<Integer, Integer> origPageStruct = new HashMap<>();
        for (Map<String, Object> pp : origPages)
            origPageStruct.put(toInt(pp.get("page")), toInt(pp.get("structElements")));
        double pageSum = 0; int pageCount = 0;
        for (Map<String, Object> pp : outputPages) {
            int pg     = toInt(pp.get("page"));
            int origN  = origPageStruct.getOrDefault(pg, 0);
            int outN   = toInt(pp.get("structElements"));
            if (origN == 0) continue;
            pageSum += Math.min(1.0, outN / (double) origN);
            pageCount++;
        }
        double pageTaggingScore = pageCount > 0 ? pageSum / pageCount : 1.0;

        // ── 4. Figure alt text score ──────────────────────────────────────────
        // (good alt + decorative + nonStruct) / original figure count
        // Decorative (empty alt) and NonStruct (converted in Stage 6) both count
        // as correctly handled — we don't penalise for marking a figure decorative.
        int origFigures = toInt(origTags.get("Figure"));
        int handled     = figureAltStats.getOrDefault("goodAlt", 0)
                        + figureAltStats.getOrDefault("decorative", 0)
                        + nonStructCount;
        double figureScore = origFigures == 0 ? 1.0
            : Math.min(1.0, handled / (double) origFigures);

        // ── 5. Weighted overall ───────────────────────────────────────────────
        double overall = tagTypeScore   * 0.35
                       + headingScore   * 0.30
                       + pageTaggingScore * 0.20
                       + figureScore    * 0.15;

        // ── Build report ──────────────────────────────────────────────────────
        Map<String, Object> evalMeta = new LinkedHashMap<>();
        evalMeta.put("originalPdf",      originalPdf.getFileName().toString());
        evalMeta.put("pipelineOutput",   outputPdf.getFileName().toString());
        evalMeta.put("timestamp",        Instant.now().toString());

        Map<String, Object> scores = new LinkedHashMap<>();
        scores.put("tagTypeScore",       r2(tagTypeScore));
        scores.put("headingScore",       r2(headingScore));
        scores.put("pageTaggingScore",   r2(pageTaggingScore));
        scores.put("figureAltTextScore", r2(figureScore));
        scores.put("overallScore",       r2(overall));
        scores.put("overallPercent",     Math.round(overall * 100) + "%");

        Map<String, Object> origSummary = new LinkedHashMap<>();
        origSummary.put("totalStructElements", toInt(orig.get("totalStructElements")));
        origSummary.put("tagTypeCounts",       origTags);
        origSummary.put("headings",            origH.size());

        Map<String, Object> outputSummary = new LinkedHashMap<>();
        outputSummary.put("totalStructElements", toInt(output.get("totalStructElements")));
        outputSummary.put("tagTypeCounts",       outputTags);
        outputSummary.put("headings",            outputH.size());
        outputSummary.put("untaggedItemsFound",  output.get("untaggedItemsFound"));
        outputSummary.put("pagesWithGaps",       output.get("pagesWithGaps"));

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("tagTypeComparison",  tagDetail);
        details.put("headingComparison",  headingDetail);
        details.put("figureAltText",      figureAltStats);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("evaluation",    evalMeta);
        report.put("scores",        scores);
        report.put("original",      origSummary);
        report.put("pipelineOutput",outputSummary);
        report.put("details",       details);
        return report;
    }

    // =========================================================================
    // Pretty-print summary
    // =========================================================================

    @SuppressWarnings("unchecked")
    static void printSummary(Map<String, Object> report) {
        Map<String, Object> scores = (Map<String, Object>) report.get("scores");
        Map<String, Object> details = (Map<String, Object>) report.get("details");
        Map<String, Object> tagDetail = (Map<String, Object>) details.get("tagTypeComparison");
        Map<String, Object> headingDetail = (Map<String, Object>) details.get("headingComparison");
        Map<String, Integer> figAlt = (Map<String, Integer>) details.get("figureAltText");

        System.out.println();
        System.out.println("┌────────────────────────────────────────────────────┐");
        System.out.println("│              PIPELINE ACCURACY REPORT              │");
        System.out.println("├──────────────────────────┬─────────┬───────────────┤");
        System.out.println("│ Dimension                │  Score  │ Weight        │");
        System.out.println("├──────────────────────────┼─────────┼───────────────┤");
        System.out.printf( "│ Tag type accuracy        │  %5s  │ 35%%           │%n", scores.get("tagTypeScore"));
        System.out.printf( "│ Heading accuracy         │  %5s  │ 30%%           │%n", scores.get("headingScore"));
        System.out.printf( "│ Page tagging coverage    │  %5s  │ 20%%           │%n", scores.get("pageTaggingScore"));
        System.out.printf( "│ Figure alt text          │  %5s  │ 15%%           │%n", scores.get("figureAltTextScore"));
        System.out.println("├──────────────────────────┼─────────┼───────────────┤");
        System.out.printf( "│ OVERALL SCORE            │  %5s  │  %s           │%n",
            scores.get("overallScore"), scores.get("overallPercent"));
        System.out.println("└──────────────────────────┴─────────┴───────────────┘");

        System.out.println();
        System.out.println("Tag breakdown (original → pipeline):");
        for (Map.Entry<String, Object> e : tagDetail.entrySet()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> d = (Map<String, Object>) e.getValue();
            System.out.printf("  %-8s %3d → %-3d  (score %.2f)%n",
                e.getKey(), toInt(d.get("original")), toInt(d.get("output")),
                ((Number) d.get("score")).doubleValue());
        }

        System.out.println();
        System.out.println("Heading breakdown (original → pipeline):");
        for (Map.Entry<String, Object> e : headingDetail.entrySet()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> d = (Map<String, Object>) e.getValue();
            System.out.printf("  %-4s  %3d → %-3d  (score %.2f)%n",
                e.getKey(), toInt(d.get("original")), toInt(d.get("output")),
                ((Number) d.get("score")).doubleValue());
        }

        if (figAlt.get("total") > 0) {
            System.out.println();
            System.out.println("Figure alt text:");
            System.out.printf("  Total figures in original: %d%n", figAlt.get("total"));
            System.out.printf("  Good alt text (Gemini):    %d%n", figAlt.get("goodAlt"));
            System.out.printf("  Decorative (empty alt):    %d%n", figAlt.get("decorative"));
            System.out.printf("  Placeholder (review):      %d%n", figAlt.get("placeholder"));
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    @SuppressWarnings("unchecked")
    static Map<String, Object> asTagMap(Object o) {
        if (o instanceof Map) return (Map<String, Object>) o;
        return Collections.emptyMap();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> asList(Object o) {
        if (o instanceof List) return (List<Map<String, Object>>) o;
        return Collections.emptyList();
    }

    static int toInt(Object v) {
        if (v == null) return 0;
        if (v instanceof Number) return ((Number) v).intValue();
        try { return Integer.parseInt(v.toString()); } catch (Exception e) { return 0; }
    }

    static double r2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    static Path findProjectRoot(Path pdf) {
        Path p = pdf.getParent();
        while (p != null) {
            if (Files.isDirectory(p.resolve("python")) || Files.isDirectory(p.resolve("outputs"))) return p;
            p = p.getParent();
        }
        return pdf.getParent();
    }
}
