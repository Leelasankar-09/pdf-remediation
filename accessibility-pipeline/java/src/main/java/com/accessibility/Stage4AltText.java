package com.accessibility;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.itextpdf.kernel.geom.Rectangle;
import com.itextpdf.kernel.pdf.PdfDictionary;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfIndirectReference;
import com.itextpdf.kernel.pdf.PdfName;
import com.itextpdf.kernel.pdf.PdfNumber;
import com.itextpdf.kernel.pdf.PdfObject;
import com.itextpdf.kernel.pdf.PdfPage;
import com.itextpdf.kernel.pdf.PdfReader;
import com.itextpdf.kernel.pdf.PdfStream;
import com.itextpdf.kernel.pdf.PdfString;
import com.itextpdf.kernel.pdf.PdfWriter;
import com.itextpdf.kernel.pdf.WriterProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.accessibility.PipelineModels.PipelinePaths;
import com.accessibility.PipelineModels.TaggedRegion;

/**
 * Stage 4: Alt text enrichment.
 * Walks the struct tree, finds /Figure elements without /Alt, gets each
 * figure's bbox via its MCID, renders with PageRenderer, and calls Gemini
 * for classification + alt text.
 */
class Stage4AltText {

    /** Placeholder /Alt set on figures when Gemini was unavailable or failed. */
    static final String ALT_PLACEHOLDER_PREFIX =
        "Figure - alt text not generated; manual review required";

    static void stage4AltText(PipelinePaths paths) throws IOException {
        System.out.println("\n[Stage 4] Alt text enrichment");
        Path src = Files.exists(paths.injectedPdf) ? paths.injectedPdf : paths.inputPdf;
        if (!Files.exists(src)) {
            System.err.println("[error] no input found: " + src);
            return;
        }
        String apiKey = Remediator.resolveApiKey();
        boolean hasKey = apiKey != null && !apiKey.isBlank();
        GeminiClient gemini = hasKey ? new GeminiClient(apiKey) : null;
        if (!hasKey) {
            System.out.println("  GEMINI_API_KEY not set — figures will get placeholder alt (review required)");
        }

        // Collect all /Figure elements that need alt text
        List<FigureTask> figures = new ArrayList<>();
        try (PdfReader reader = new PdfReader(src.toString());
             PdfWriter writer = new PdfWriter(paths.altEnrichedPdf.toString(), new WriterProperties().setFullCompressionMode(false));
             PdfDocument doc  = new PdfDocument(reader, writer)) {

            if (!doc.isTagged() || doc.getStructTreeRoot() == null) {
                System.out.println("  No struct tree — nothing to enrich");
                return;
            }

            // Page object -> page number map
            Map<com.itextpdf.kernel.pdf.PdfIndirectReference, Integer> pageToNum = new HashMap<>();
            for (int i = 1; i <= doc.getNumberOfPages(); i++) {
                pageToNum.put(doc.getPage(i).getPdfObject().getIndirectReference(), i);
            }

            // Per-page MCID -> bbox lookup (computed lazily on demand)
            Map<Integer, Map<Integer, double[]>> mcidBboxByPage = new HashMap<>();

            collectFigures(doc.getStructTreeRoot().getPdfObject(), null, pageToNum,
                           mcidBboxByPage, doc, figures);

            // For figures with a degenerate bbox (null, or far narrower than tall —
            // common with image-as-glyph PDFs where <XXXX> Tj renders an image via a
            // symbol font), fall back to the exact bboxes recorded in the stage-2 plan.
            applyPlanBboxFallback(paths.tagPlanJson, figures);

            // Last-resort fallback: figures still without a bbox get the full page
            // dimensions so Gemini can at least see the page and describe the figure.
            int pageFallbackCount = 0;
            for (FigureTask f : figures) {
                if (f.bbox == null && f.needsAlt && f.pageNum != null) {
                    try {
                        PdfPage pg = doc.getPage(f.pageNum);
                        Rectangle mb = pg.getMediaBox();
                        if (mb != null) {
                            f.bbox = new double[]{mb.getX(), mb.getY(),
                                                  mb.getX() + mb.getWidth(),
                                                  mb.getY() + mb.getHeight()};
                            f.usedPageFallback = true;
                            pageFallbackCount++;
                        }
                    } catch (Exception ignored) {}
                }
            }
            if (pageFallbackCount > 0)
                System.out.printf("  Full-page bbox fallback:  %d figure(s)%n", pageFallbackCount);

            int totalFigures = figures.size();
            int needAlt = 0;
            for (FigureTask f : figures) if (f.bbox != null && f.needsAlt) needAlt++;
            System.out.println("  Total /Figure elements: " + totalFigures);
            System.out.println("  Need alt text:          " + needAlt);

            if (needAlt == 0) {
                System.out.println("  Nothing to enrich");
                return;
            }

            // Render + classify in parallel (only when Gemini is available)
            if (hasKey) {
                renderAndClassifyFigures(src, figures, gemini);
            }

            // Apply results back to the struct elements (must run while doc is open).
            // Keep existing alt untouched. Decorative -> empty alt (stage 6 will demote).
            // Gemini failure -> leave /Alt unset so validators flag it as missing.
            int applied = 0, decorative = 0, skipped = 0;
            for (FigureTask f : figures) {
                if (!f.needsAlt) continue;  // Figure already had alt; do not overwrite.

                if (f.result == null) {
                    // Gemini failed — do not set /Alt; validator will catch missing alt.
                    skipped++;
                    continue;
                }
                String cls = (String) f.result.getOrDefault("classification", "informative");
                String alt = (String) f.result.getOrDefault("alt_text", "");
                Object actual = f.result.get("actual_text");
                if ("decorative".equals(cls)) {
                    f.structElem.put(PdfName.Alt, new PdfString(""));
                    decorative++;
                } else if (alt == null || alt.isBlank()) {
                    // Gemini returned no description — leave unset, same as failure.
                    skipped++;
                } else {
                    f.structElem.put(PdfName.Alt, new PdfString(alt));
                    if (!f.usedPageFallback && actual instanceof String && !((String) actual).isBlank()) {
                        f.structElem.put(PdfName.ActualText, new PdfString((String) actual));
                    }
                    applied++;
                }
            }
            System.out.println("  Alt text set (Gemini):    " + applied);
            System.out.println("  Decorative (empty alt):   " + decorative);
            System.out.println("  Skipped (Gemini failed):  " + skipped);
        }
        System.out.println("  Output: " + paths.altEnrichedPdf);
    }

    /**
     * For Figure tasks whose MCID-derived bbox is null or suspiciously narrow
     * (width < height/4), substitute the corresponding bbox from the stage-2
     * plan JSON.
     */
    static void applyPlanBboxFallback(Path planJson, List<FigureTask> figures) {
        if (!Files.exists(planJson)) return;
        try {
            ObjectMapper om = new ObjectMapper();
            com.fasterxml.jackson.databind.JsonNode root = om.readTree(planJson.toFile());
            com.fasterxml.jackson.databind.JsonNode items =
                root.isArray() ? root : root.path("items");
            if (!items.isArray()) return;

            // Group plan Figure bboxes by page (1-indexed).
            Map<Integer, List<double[]>> planByPage = new LinkedHashMap<>();
            for (com.fasterxml.jackson.databind.JsonNode item : items) {
                if (!"Figure".equals(item.path("pdfTag").asText())) continue;
                int page = item.path("page").asInt(1);
                com.fasterxml.jackson.databind.JsonNode bboxNode = item.path("bbox");
                if (!bboxNode.isArray() || bboxNode.size() < 4) continue;
                double[] b = {bboxNode.get(0).asDouble(), bboxNode.get(1).asDouble(),
                              bboxNode.get(2).asDouble(), bboxNode.get(3).asDouble()};
                planByPage.computeIfAbsent(page, k -> new ArrayList<>()).add(b);
            }

            // Match struct Figure tasks to plan items: group tasks by page, then
            // match by index within the page.
            Map<Integer, List<FigureTask>> tasksByPage = new LinkedHashMap<>();
            for (FigureTask f : figures) {
                int pg = f.pageNum != null ? f.pageNum : 0;
                tasksByPage.computeIfAbsent(pg, k -> new ArrayList<>()).add(f);
            }

            int patched = 0;
            for (Map.Entry<Integer, List<FigureTask>> entry : tasksByPage.entrySet()) {
                int page = entry.getKey();
                List<FigureTask> pageFigs = entry.getValue();
                List<double[]> planFigs = planByPage.getOrDefault(page, Collections.emptyList());
                for (int i = 0; i < pageFigs.size() && i < planFigs.size(); i++) {
                    FigureTask f = pageFigs.get(i);
                    double[] pb = planFigs.get(i);
                    double w = (f.bbox != null) ? f.bbox[2] - f.bbox[0] : 0;
                    double h = (f.bbox != null) ? f.bbox[3] - f.bbox[1] : 0;
                    double mcidArea = w * h;
                    double planArea = (pb[2] - pb[0]) * (pb[3] - pb[1]);
                    boolean degenerate = f.bbox == null || w < h / 4.0
                        || w < 50.0 || h < 50.0
                        || (planArea > 0 && mcidArea > planArea * 5);
                    if (degenerate) {
                        f.bbox = pb;
                        patched++;
                    }
                }
            }
            if (patched > 0)
                System.out.println("  Plan bbox fallback applied: " + patched + " figure(s)");
        } catch (Exception e) {
            System.err.println("[stage4 planBbox] " + e.getMessage());
        }
    }

    /** Recursively collect /Figure struct elements with their MCIDs and bboxes. */
    static void collectFigures(PdfObject node, Integer inheritedPage,
                               Map<com.itextpdf.kernel.pdf.PdfIndirectReference, Integer> pageToNum,
                               Map<Integer, Map<Integer, double[]>> mcidBboxByPage,
                               PdfDocument doc, List<FigureTask> out) throws IOException {
        if (!(node instanceof PdfDictionary)) return;
        PdfDictionary n = (PdfDictionary) node;

        Integer curPage = inheritedPage;
        PdfObject pg = n.get(PdfName.Pg);
        if (pg != null && pg.getIndirectReference() != null) {
            Integer pn = pageToNum.get(pg.getIndirectReference());
            if (pn != null) curPage = pn;
        }

        PdfName role = n.getAsName(PdfName.S);
        if (role != null && PdfName.Figure.equals(role)) {
            FigureTask task = new FigureTask();
            task.structElem = n;
            task.pageNum = curPage;
            // Already has non-empty /Alt? skip enrichment
            PdfString existingAlt = n.getAsString(PdfName.Alt);
            task.needsAlt = (existingAlt == null || existingAlt.toUnicodeString().isBlank());

            // Collect every MCID in this Figure's subtree
            List<Integer> mcids = new ArrayList<>();
            collectMcidsInSubtree(n, mcids);

            // Compute bbox via per-page MCID lookup
            if (curPage != null && !mcids.isEmpty()) {
                Map<Integer, double[]> pageMap = mcidBboxByPage.computeIfAbsent(curPage, p -> {
                    try { return buildMcidBboxMap(doc.getPage(p)); }
                    catch (IOException e) { return Collections.emptyMap(); }
                });
                double x0 = Double.POSITIVE_INFINITY, y0 = Double.POSITIVE_INFINITY;
                double x1 = Double.NEGATIVE_INFINITY, y1 = Double.NEGATIVE_INFINITY;
                for (int m : mcids) {
                    double[] b = pageMap.get(m);
                    if (b == null) continue;
                    x0 = Math.min(x0, b[0]); y0 = Math.min(y0, b[1]);
                    x1 = Math.max(x1, b[2]); y1 = Math.max(y1, b[3]);
                }
                if (x0 < x1 && y0 < y1) task.bbox = new double[]{x0, y0, x1, y1};
            }
            out.add(task);
        }

        // Recurse
        PdfObject k = n.get(PdfName.K);
        if (k instanceof com.itextpdf.kernel.pdf.PdfArray) {
            for (PdfObject kk : (com.itextpdf.kernel.pdf.PdfArray) k) {
                if (kk instanceof PdfDictionary) collectFigures(kk, curPage, pageToNum, mcidBboxByPage, doc, out);
            }
        } else if (k instanceof PdfDictionary) {
            collectFigures(k, curPage, pageToNum, mcidBboxByPage, doc, out);
        }
    }

    /**
     * Walk a struct subtree and collect every MCID found, regardless of depth.
     */
    static void collectMcidsInSubtree(PdfDictionary node, List<Integer> out) {
        if (node == null) return;
        PdfObject k = node.get(PdfName.K);
        if (k == null) return;
        if (k instanceof PdfNumber) { out.add(((PdfNumber) k).intValue()); return; }
        if (k instanceof com.itextpdf.kernel.pdf.PdfArray) {
            for (PdfObject kk : (com.itextpdf.kernel.pdf.PdfArray) k) collectMcidFromChild(kk, out);
        } else {
            collectMcidFromChild(k, out);
        }
    }

    private static void collectMcidFromChild(PdfObject child, List<Integer> out) {
        if (child instanceof PdfNumber) { out.add(((PdfNumber) child).intValue()); return; }
        if (!(child instanceof PdfDictionary)) return;
        PdfDictionary d = (PdfDictionary) child;
        // Marked-content reference: { /Type /MCR, /MCID n, ... }
        PdfNumber direct = d.getAsNumber(PdfName.MCID);
        if (direct != null) { out.add(direct.intValue()); return; }
        // Object reference (linked annotation/form) — has no rendered MCID.
        PdfName type = d.getAsName(PdfName.Type);
        if (type != null && "OBJR".equals(type.getValue())) return;
        // Otherwise treat as nested StructElem and recurse.
        collectMcidsInSubtree(d, out);
    }

    /** Build {mcid: bbox} for one page by re-walking its content stream. */
    static Map<Integer, double[]> buildMcidBboxMap(PdfPage page) throws IOException {
        ContentStreamWalker w = new ContentStreamWalker();
        w.walk(page);
        Map<Integer, double[]> result = new HashMap<>();
        for (TaggedRegion tr : w.existingTagged) {
            if (tr.mcid == null) continue;
            result.put(tr.mcid, new double[]{tr.x0, tr.y0, tr.x1, tr.y1});
        }
        return result;
    }

    /** Render each figure region and call Gemini for alt text in parallel. */
    static void renderAndClassifyFigures(Path inputPdf, List<FigureTask> figures, GeminiClient gemini)
            throws IOException {
        List<FigureTask> work = new ArrayList<>();
        for (FigureTask f : figures) if (f.needsAlt && f.bbox != null) work.add(f);
        if (work.isEmpty()) return;

        try (PageRenderer renderer = new PageRenderer(inputPdf)) {
            runAltTextBatch(work, renderer, gemini, "alt text");

            // Retry figures that failed or came back with blank alt text
            List<FigureTask> retry = new ArrayList<>();
            for (FigureTask f : work) {
                if (f.result == null) { retry.add(f); continue; }
                String alt = (String) f.result.getOrDefault("alt_text", "");
                String cls = (String) f.result.getOrDefault("classification", "informative");
                if (!"decorative".equals(cls) && (alt == null || alt.isBlank())) retry.add(f);
            }
            if (!retry.isEmpty()) {
                System.out.printf("  Retrying %d figures that failed or returned blank alt...%n", retry.size());
                try { Thread.sleep(3000); } catch (InterruptedException ignore) {}
                runAltTextBatch(retry, renderer, gemini, "retry");
            }
        }
    }

    /**
     * Phase 1: render all figures to PNG bytes single-threaded (PDFBox renderer
     * is not thread-safe, so renders must be serial).
     * Phase 2: fire all Gemini altText calls in parallel.
     */
    static void runAltTextBatch(List<FigureTask> work, PageRenderer renderer,
            GeminiClient gemini, String label) {
        int total = work.size();
        long start = System.currentTimeMillis();

        // Phase 1: render images (serial, fast — no Gemini wait here)
        Map<FigureTask, byte[]> pngs = new java.util.LinkedHashMap<>();
        for (FigureTask f : work) {
            try {
                pngs.put(f, renderer.renderRegion(f.pageNum, f.bbox, 60, 60));
            } catch (Exception e) {
                pngs.put(f, null);
                synchronized (System.err) {
                    System.err.println("[stage4 render err p" + f.pageNum + "] "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
                }
            }
        }

        // Phase 2: Gemini calls — all in parallel
        int workers = Math.min(total, 32);
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        AtomicInteger done = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();
        for (FigureTask f : work) {
            byte[] png = pngs.get(f);
            futures.add(pool.submit(() -> {
                try {
                    if (png != null) {
                        f.result = callWithRetry(() -> gemini.altText(png), 3, 500);
                    }
                } catch (Exception e) {
                    f.result = null;
                    synchronized (System.err) {
                        System.err.println("[stage4 " + label + " err p" + f.pageNum + "] "
                            + e.getClass().getSimpleName() + ": " + e.getMessage());
                    }
                } finally {
                    int n = done.incrementAndGet();
                    if (n % 5 == 0 || n == total) {
                        double rate = n / Math.max(0.001, (System.currentTimeMillis() - start) / 1000.0);
                        double eta  = (total - n) / Math.max(0.001, rate);
                        System.out.printf("    [%d/%d] %s (%.1f/s, ETA %.0fs)%n", n, total, label, rate, eta);
                    }
                }
            }));
        }
        for (Future<?> fut : futures) { try { fut.get(); } catch (Exception ignore) {} }
        pool.shutdown();
        try { pool.awaitTermination(30, TimeUnit.MINUTES); } catch (InterruptedException ignore) {}
    }

    @FunctionalInterface
    interface GeminiCall<T> { T run() throws Exception; }

    static <T> T callWithRetry(GeminiCall<T> call, int maxAttempts, long initialBackoffMs) throws Exception {
        Exception last = null;
        long backoff = initialBackoffMs;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return call.run();
            } catch (Exception e) {
                last = e;
                String msg = e.getMessage() == null ? "" : e.getMessage();
                boolean transient_ = (e instanceof java.io.IOException)
                    || msg.contains("Connection reset")
                    || msg.contains("HTTP 5")
                    || msg.contains("HTTP 429");
                if (!transient_ || attempt == maxAttempts) throw e;
                try { Thread.sleep(backoff); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw ie; }
                backoff *= 2;
            }
        }
        throw last == null ? new RuntimeException("retry exhausted") : last;
    }

    /** Per-figure task bundle for Stage 4. */
    static class FigureTask {
        PdfDictionary structElem;
        Integer pageNum;
        double[] bbox;
        boolean needsAlt;
        boolean usedPageFallback;     // true when bbox came from full-page fallback
        Map<String, Object> result;   // {classification, alt_text, actual_text}
    }
}
