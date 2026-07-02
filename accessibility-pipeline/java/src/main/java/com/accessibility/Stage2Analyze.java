package com.accessibility;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfReader;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.accessibility.PipelineModels.PipelinePaths;
import com.accessibility.PipelineModels.PlanItem;
import com.accessibility.PipelineModels.RenderTask;
import com.accessibility.PipelineModels.TaggedRegion;
import com.accessibility.ContentStreamWalker.TextBlock;
import com.accessibility.ContentStreamWalker.ImageBlock;

/**
 * Stage 2 (Plan path): walk every page, classify content blocks, produce 02_tag_plan.json.
 */
class Stage2Analyze {

    static void stage2Analyze(PipelinePaths paths) throws IOException {
        System.out.println("\n[Stage 2] Building tag plan");

        String apiKey = Remediator.resolveApiKey();
        boolean useGemini = apiKey != null && !apiKey.isBlank();
        GeminiClient gemini = useGemini ? new GeminiClient(apiKey) : null;
        System.out.println("  Classifier: " + (useGemini ? "Gemini Vision (gemini-2.5-flash)" : "font-ratio heuristic"));

        List<PlanItem> plan = new ArrayList<>();

        Map<Integer, List<TaggedRegion>> existingTagsByPage = new LinkedHashMap<>();
        Map<Integer, List<TextBlock>>    textsByPage        = new LinkedHashMap<>();
        Map<Integer, List<ImageBlock>>   imagesByPage       = new LinkedHashMap<>();
        Map<Integer, double[]> pageDims = new LinkedHashMap<>();
        Set<Integer> pagesWithGaps = new java.util.LinkedHashSet<>();

        try (PdfReader reader = new PdfReader(paths.inputPdf.toString());
             PdfDocument doc  = new PdfDocument(reader)) {

            int pageCount = doc.getNumberOfPages();
            for (int pageNum = 1; pageNum <= pageCount; pageNum++) {
                com.itextpdf.kernel.pdf.PdfPage page = doc.getPage(pageNum);
                ContentStreamWalker walker = new ContentStreamWalker();
                walker.walk(page);

                com.itextpdf.kernel.geom.Rectangle mediaBox = page.getPageSize();
                double pageW = mediaBox.getWidth();
                double pageH = mediaBox.getHeight();

                existingTagsByPage.put(pageNum, walker.existingTagged);
                textsByPage.put(pageNum, walker.textBlocks);
                imagesByPage.put(pageNum, walker.imageBlocks);
                pageDims.put(pageNum, new double[]{pageW, pageH});

                pagesWithGaps.add(pageNum);  // always send every page to Gemini
                System.out.printf("  page %d: existing tags %d%n",
                    pageNum, walker.existingTagged.size());
            }
        }

        // Pass 2: classify blocks
        if (useGemini && !pagesWithGaps.isEmpty()) {
            Map<Integer, double[]> gapPageDims = new LinkedHashMap<>();
            for (int pn : pagesWithGaps)
                if (pageDims.containsKey(pn)) gapPageDims.put(pn, pageDims.get(pn));
            classifyWithGeminiFreeForm(paths.inputPdf, plan, existingTagsByPage,
                    textsByPage, imagesByPage, gapPageDims, gemini);
            plan.sort((a, b) -> {
                int pc = Integer.compare(a.page, b.page);
                if (pc != 0) return pc;
                int ao = a.readingOrder == null ? Integer.MAX_VALUE : a.readingOrder;
                int bo = b.readingOrder == null ? Integer.MAX_VALUE : b.readingOrder;
                return Integer.compare(ao, bo);
            });
        }

        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
            .writeValue(paths.tagPlanJson.toFile(), plan);
        System.out.println("  Plan items: " + plan.size());
        System.out.println("  Output:     " + paths.tagPlanJson);

        // Update inspection JSON with gap analysis results
        Set<Integer> planPageGaps = new java.util.LinkedHashSet<>();
        for (PlanItem it : plan) planPageGaps.add(it.page);
        String finalTagStatus = plan.isEmpty() ? "fully-tagged" : "partially-tagged";
        try {
            ObjectMapper om = new ObjectMapper();
            @SuppressWarnings("unchecked")
            Map<String, Object> snap = om.readValue(paths.inspectionJson.toFile(), Map.class);
            snap.put("untaggedItemsFound", plan.size());
            snap.put("pagesWithGaps", new ArrayList<>(planPageGaps));
            snap.put("tagStatus", finalTagStatus);
            om.enable(SerializationFeature.INDENT_OUTPUT).writeValue(paths.inspectionJson.toFile(), snap);
        } catch (Exception e) {
            System.err.println("  [warn] could not update inspection JSON: " + e.getMessage());
        }
        System.out.println("  Tag status: " + finalTagStatus
            + (planPageGaps.isEmpty() ? "" : " (gaps on pages " + planPageGaps + ")"));
    }

    /**
     * Full-page Gemini classification: group blocks by page, render each page once
     * with numbered orange bounding boxes, send one image per page to Gemini, apply results.
     */
    static void classifyWithGemini(Path inputPdf, List<PlanItem> plan, List<RenderTask> tasks, GeminiClient gemini)
            throws IOException {
        Map<Integer, List<RenderTask>> byPage = new LinkedHashMap<>();
        for (RenderTask t : tasks) byPage.computeIfAbsent(t.page, k -> new ArrayList<>()).add(t);

        int pageCount = byPage.size();
        System.out.printf("  Classifying %d blocks across %d pages via Gemini (full-page)...%n",
            tasks.size(), pageCount);

        int workers = pageCount;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        AtomicInteger pagesProcessed = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();

        try (PageRenderer renderer = new PageRenderer(inputPdf)) {
            for (Map.Entry<Integer, List<RenderTask>> entry : byPage.entrySet()) {
                int pageNum = entry.getKey();
                List<RenderTask> pageTasks = entry.getValue();

                futures.add(pool.submit(() -> {
                    int done = pagesProcessed.incrementAndGet();
                    System.out.printf("    page %d (%d/%d, %d blocks)%n",
                        pageNum, done, pageCount, pageTasks.size());
                    try {
                        byte[] pagePng = renderer.renderPageWithBoxes(pageNum, pageTasks);

                        List<String> summaries = new ArrayList<>();
                        for (int i = 0; i < pageTasks.size(); i++) {
                            RenderTask t = pageTasks.get(i);
                            String txt = t.text == null ? "" : (t.text.length() > 100 ? t.text.substring(0, 100) : t.text);
                            String fs  = t.fontSize == null ? "?" : String.format(Locale.ROOT, "%.1f", t.fontSize);
                            summaries.add(String.format(Locale.ROOT,
                                "[%d] text=\"%s\" fontSize=%spt", i + 1, txt.replace("\"", "'"), fs));
                        }

                        double bodyFs = pageTasks.get(0).bodyFs;
                        double pageW  = pageTasks.get(0).pageW;
                        double pageH  = pageTasks.get(0).pageH;

                        List<Map<String, Object>> results = Stage4AltText.callWithRetry(
                            () -> gemini.classifyPage(pagePng, summaries, bodyFs, pageW, pageH),
                            3, 1000
                        );

                        for (Map<String, Object> res : results) {
                            Object boxObj = res.get("box");
                            if (!(boxObj instanceof Number)) continue;
                            int boxIdx = ((Number) boxObj).intValue() - 1;
                            if (boxIdx < 0 || boxIdx >= pageTasks.size()) continue;
                            RenderTask t = pageTasks.get(boxIdx);
                            PlanItem it  = plan.get(t.planIndex);
                            Object tag = res.get("pdf_tag");
                            if (tag instanceof String) {
                                String s = (String) tag;
                                if (Arrays.asList("H1","H2","H3","H4","H5","H6","P","LI","Figure","Artifact","TH","TD").contains(s)) {
                                    it.pdfTag = s;
                                    if (s.startsWith("H")) {
                                        try { it.level = Integer.parseInt(s.substring(1)); } catch (Exception ignore) {}
                                    }
                                    it.isArtifact = "Artifact".equals(s);
                                }
                            }
                            Object lvl = res.get("level");
                            if (lvl instanceof Number) it.level = ((Number) lvl).intValue();
                            Object order = res.get("reading_order");
                            if (order instanceof Number) it.readingOrder = ((Number) order).intValue();
                        }
                    } catch (Exception e) {
                        System.err.println("  [stage2 classify err page " + pageNum + "] "
                            + e.getClass().getSimpleName() + ": " + e.getMessage());
                    }
                    return null;
                }));
            }

            pool.shutdown();
            try { pool.awaitTermination(30, TimeUnit.MINUTES); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        } finally {
            if (!pool.isShutdown()) pool.shutdownNow();
        }
    }

    /**
     * Gemini free-form detection: sends each page as a clean image,
     * asks Gemini to detect all content blocks and return their bboxes, tag types, and reading order.
     */
    @SuppressWarnings("unchecked")
    static void classifyWithGeminiFreeForm(
            Path inputPdf, List<PlanItem> plan,
            Map<Integer, List<TaggedRegion>> existingTagsByPage,
            Map<Integer, List<TextBlock>>    textsByPage,
            Map<Integer, List<ImageBlock>>   imagesByPage,
            Map<Integer, double[]> pageDims,
            GeminiClient gemini) throws IOException {

        int pageCount = pageDims.size();
        ExecutorService pool = Executors.newFixedThreadPool(pageCount);
        java.util.concurrent.ConcurrentHashMap<Integer, List<PlanItem>> resultsByPage =
            new java.util.concurrent.ConcurrentHashMap<>();
        AtomicInteger done = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();

        try (PageRenderer renderer = new PageRenderer(inputPdf)) {
            for (Map.Entry<Integer, double[]> entry : pageDims.entrySet()) {
                int pageNum = entry.getKey();
                double pageW = entry.getValue()[0];
                double pageH = entry.getValue()[1];
                List<TaggedRegion> existing =
                    existingTagsByPage.getOrDefault(pageNum, Collections.emptyList());
                List<TextBlock>  pageTexts  =
                    textsByPage.getOrDefault(pageNum, Collections.emptyList());
                List<ImageBlock> pageImages =
                    imagesByPage.getOrDefault(pageNum, Collections.emptyList());

                futures.add(pool.submit(() -> {
                    try {
                        byte[] pagePng = renderer.renderPageClean(pageNum);
                        List<Map<String, Object>> blocks;
                        boolean hasExisting = !existing.isEmpty();
                        // Up to 4 attempts — retry on EMPTY responses too (Gemini sometimes
                        // returns [] for a page transiently, which would leave the entire
                        // page untagged). Backoff between empty-retries.
                        int attempts = 0;
                        do {
                            attempts++;
                            if (hasExisting) {
                                final int _a = attempts;
                                List<double[]> existingBboxes = new ArrayList<>();
                                for (TaggedRegion tr : existing) {
                                    existingBboxes.add(new double[]{tr.x0, tr.y0, tr.x1, tr.y1});
                                }
                                blocks = Stage4AltText.callWithRetry(
                                    () -> gemini.classifyPageWithExisting(pagePng, pageW, pageH, existingBboxes),
                                    3, 1000);
                            } else {
                                blocks = Stage4AltText.callWithRetry(
                                    () -> gemini.classifyPageFreeForm(pagePng, pageW, pageH), 3, 1000);
                            }
                            if (blocks != null && !blocks.isEmpty()) break;
                            if (attempts < 4) {
                                System.out.printf("  page %d: Gemini returned empty, retry %d/3...%n",
                                    pageNum, attempts);
                                try { Thread.sleep(1500L * attempts); } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt(); break;
                                }
                            }
                        } while (attempts < 4);
                        if (blocks == null || blocks.isEmpty()) {
                            System.err.printf("  [stage2] page %d: Gemini returned empty after %d attempts — page will be untagged%n",
                                pageNum, attempts);
                            blocks = new ArrayList<>();
                        }

                        List<PlanItem> pageItems = new ArrayList<>();
                        for (Map<String, Object> block : blocks) {
                            Object orderObj = block.get("reading_order");
                            Object bboxObj  = block.get("bbox");
                            if (!(bboxObj instanceof List)) continue;
                            List<?> bboxList = (List<?>) bboxObj;
                            if (bboxList.size() < 4) continue;

                            // Check if this is an existing-only block
                            Object isExistingObj = block.get("is_existing");
                            boolean isExisting = isExistingObj instanceof Boolean && (Boolean) isExistingObj;

                            double yMin = ((Number) bboxList.get(0)).doubleValue() / 1000.0;
                            double xMin = ((Number) bboxList.get(1)).doubleValue() / 1000.0;
                            double yMax = ((Number) bboxList.get(2)).doubleValue() / 1000.0;
                            double xMax = ((Number) bboxList.get(3)).doubleValue() / 1000.0;

                            double pdfX0 = Math.max(0, xMin * pageW);
                            double pdfX1 = Math.min(pageW, xMax * pageW);
                            double pdfY0 = Math.max(0, (1.0 - yMax) * pageH);
                            double pdfY1 = Math.min(pageH, (1.0 - yMin) * pageH);

                            // Expand Gemini's bbox to fit any text/image draw operator that
                            // mostly overlaps it. Gemini often returns tight boxes that cut
                            // off the last character of a heading (e.g. "Simmons" → "Sim").
                            // Expand-only — never shrink — so we don't drop content.
                            double[] expanded = expandBboxToContent(
                                pdfX0, pdfY0, pdfX1, pdfY1, pageTexts, pageImages, pageW, pageH);
                            pdfX0 = expanded[0]; pdfY0 = expanded[1];
                            pdfX1 = expanded[2]; pdfY1 = expanded[3];

                            if (isExisting) {
                                // Existing tagged region — just record reading order, do not inject
                                if (pdfX1 <= pdfX0 || pdfY1 <= pdfY0) continue;
                                PlanItem item = new PlanItem();
                                item.page = pageNum;
                                item.bbox = new double[]{pdfX0, pdfY0, pdfX1, pdfY1};
                                item.pdfTag = "P"; // placeholder, won't be injected
                                item.isExistingOnly = true;
                                item.readingOrder = orderObj instanceof Number
                                    ? ((Number) orderObj).intValue() : 999;
                                pageItems.add(item);
                            } else {
                                // New untagged region — apply covered-fraction filter and inject
                                String tagType = (String) block.getOrDefault("tag_type", "P");

                                if (totalCoveredFraction(pdfX0, pdfY0, pdfX1, pdfY1, existing) >= 0.5)
                                    continue;

                                PlanItem item = new PlanItem();
                                item.page = pageNum;
                                item.bbox = new double[]{pdfX0, pdfY0, pdfX1, pdfY1};
                                item.pdfTag = normalizeFreeFormTag(tagType);
                                item.isArtifact = "Artifact".equals(item.pdfTag);
                                item.readingOrder = orderObj instanceof Number
                                    ? ((Number) orderObj).intValue() : 999;
                                if (item.pdfTag.startsWith("H")) {
                                    try { item.level = Integer.parseInt(item.pdfTag.substring(1)); }
                                    catch (Exception ignore) {}
                                }
                                pageItems.add(item);
                            }
                        }

                        int n = done.incrementAndGet();
                        long existingCount = pageItems.stream().filter(x -> x.isExistingOnly).count();
                        long newCount = pageItems.size() - existingCount;
                        System.out.printf("  page %d: %d new + %d existing blocks from Gemini (%d/%d)%n",
                            pageNum, newCount, existingCount, n, pageCount);
                        resultsByPage.put(pageNum, pageItems);
                    } catch (Exception e) {
                        System.err.println("  [stage2 freeform err p" + pageNum + "] "
                            + e.getClass().getSimpleName() + ": " + e.getMessage());
                    }
                    return null;
                }));
            }
            pool.shutdown();
            try { pool.awaitTermination(30, TimeUnit.MINUTES); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }

        for (int pageNum : new java.util.TreeSet<>(pageDims.keySet())) {
            plan.addAll(resultsByPage.getOrDefault(pageNum, Collections.emptyList()));
        }
    }

    /**
     * Match & Guide classifier.
     */
    @SuppressWarnings("unchecked")
    static void classifyMatchAndGuide(
            Path inputPdf,
            List<PlanItem> plan,
            List<PlanItem> heuristicPlan,
            Map<Integer, double[]> pageDims,
            Set<Integer> pagesWithGaps,
            GeminiClient gemini) throws IOException {

        int pageCount = pagesWithGaps.size();
        java.util.concurrent.ConcurrentHashMap<Integer, List<PlanItem>> resultsByPage =
            new java.util.concurrent.ConcurrentHashMap<>();
        AtomicInteger done = new AtomicInteger(0);

        Map<Integer, List<PlanItem>> heuristicByPage = new LinkedHashMap<>();
        for (PlanItem h : heuristicPlan)
            heuristicByPage.computeIfAbsent(h.page, k -> new ArrayList<>()).add(h);

        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, pageCount));
        List<Future<?>> futures = new ArrayList<>();

        try (PageRenderer renderer = new PageRenderer(inputPdf)) {
            for (int pageNum : pagesWithGaps) {
                double[] dims = pageDims.get(pageNum);
                double pageW = dims[0];
                double pageH = dims[1];
                List<PlanItem> pageHeuristic =
                    heuristicByPage.getOrDefault(pageNum, Collections.emptyList());

                futures.add(pool.submit(() -> {
                    try {
                        byte[] pagePng = renderer.renderPageClean(pageNum);

                        List<Map<String, Object>> geminiBlocks = Stage4AltText.callWithRetry(
                            () -> gemini.classifyPageFreeForm(pagePng, pageW, pageH), 3, 1000);

                        List<double[]>  gBboxes = new ArrayList<>();
                        List<String>    gTags   = new ArrayList<>();
                        List<Integer>   gOrders = new ArrayList<>();
                        for (Map<String, Object> block : geminiBlocks) {
                            Object bboxObj = block.get("bbox");
                            if (!(bboxObj instanceof List)) continue;
                            List<?> bl = (List<?>) bboxObj;
                            if (bl.size() < 4) continue;
                            double yMin = ((Number) bl.get(0)).doubleValue() / 1000.0;
                            double xMin = ((Number) bl.get(1)).doubleValue() / 1000.0;
                            double yMax = ((Number) bl.get(2)).doubleValue() / 1000.0;
                            double xMax = ((Number) bl.get(3)).doubleValue() / 1000.0;
                            gBboxes.add(new double[]{
                                xMin * pageW, (1.0 - yMax) * pageH,
                                xMax * pageW, (1.0 - yMin) * pageH
                            });
                            gTags.add(normalizeFreeFormTag(
                                (String) block.getOrDefault("tag_type", "P")));
                            Object ord = block.get("reading_order");
                            gOrders.add(ord instanceof Number ? ((Number) ord).intValue() : 999);
                        }

                        List<PlanItem> pageItems = new ArrayList<>();
                        for (PlanItem h : pageHeuristic) {
                            double bestCov = 0.0;
                            int bestIdx = -1;
                            for (int gi = 0; gi < gBboxes.size(); gi++) {
                                double cov = coveredFraction(h.bbox, gBboxes.get(gi));
                                if (cov > bestCov) { bestCov = cov; bestIdx = gi; }
                            }

                            if (bestIdx >= 0 && bestCov >= 0.30) {
                                h.pdfTag = gTags.get(bestIdx);
                                h.readingOrder = gOrders.get(bestIdx);
                                h.isArtifact = "Artifact".equals(h.pdfTag);
                                h.level = null;
                                if (h.pdfTag.startsWith("H")) {
                                    try { h.level = Integer.parseInt(h.pdfTag.substring(1)); }
                                    catch (Exception ignore) {}
                                }
                            } else {
                                h.isArtifact = true;
                                h.pdfTag = "Artifact";
                                h.readingOrder = null;
                            }
                            pageItems.add(h);
                        }

                        int n = done.incrementAndGet();
                        long matched = pageItems.stream().filter(x -> !x.isArtifact).count();
                        System.out.printf("  page %d: %d/%d matched by Gemini (%d/%d)%n",
                            pageNum, matched, pageItems.size(), n, pageCount);
                        resultsByPage.put(pageNum, pageItems);

                    } catch (Exception e) {
                        System.err.println("  [stage2 match&guide p" + pageNum + "] "
                            + e.getClass().getSimpleName() + ": " + e.getMessage());
                        resultsByPage.put(pageNum, Collections.emptyList());
                    }
                    return null;
                }));
            }
            pool.shutdown();
            try { pool.awaitTermination(30, TimeUnit.MINUTES); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }

        for (int pageNum : new java.util.TreeSet<>(pagesWithGaps))
            plan.addAll(resultsByPage.getOrDefault(pageNum, Collections.emptyList()));
    }

    /**
     * What fraction of heuristic block H is covered by Gemini block G?
     */
    static double coveredFraction(double[] hBbox, double[] gBbox) {
        double areaH = Math.max(0, (hBbox[2] - hBbox[0]) * (hBbox[3] - hBbox[1]));
        if (areaH <= 0) return 0;
        double ix0 = Math.max(hBbox[0], gBbox[0]);
        double iy0 = Math.max(hBbox[1], gBbox[1]);
        double ix1 = Math.min(hBbox[2], gBbox[2]);
        double iy1 = Math.min(hBbox[3], gBbox[3]);
        if (ix1 <= ix0 || iy1 <= iy0) return 0;
        return ((ix1 - ix0) * (iy1 - iy0)) / areaH;
    }

    static String normalizeFreeFormTag(String tag) {
        if (tag == null) return "P";
        switch (tag.trim()) {
            case "H1": case "H2": case "H3": case "H4": case "H5": case "H6":
            case "P": case "Figure": case "L": case "LI": case "Artifact":
                return tag.trim();
            default: return "P";
        }
    }

    /** Heuristic classification based on font size ratio to body text. */
    static void classifyByRatio(PlanItem it, double bodyFs) {
        double fs = it.fontSize == null ? 0 : it.fontSize;
        if (bodyFs <= 0 || fs <= 0) { it.pdfTag = "P"; return; }
        double r = fs / bodyFs;
        if (r >= 2.4)      { it.pdfTag = "H1"; it.level = 1; }
        else if (r >= 1.8) { it.pdfTag = "H2"; it.level = 2; }
        else if (r >= 1.4) { it.pdfTag = "H3"; it.level = 3; }
        else if (r >= 1.2) { it.pdfTag = "H4"; it.level = 4; }
        else               { it.pdfTag = "P"; }
    }

    static double medianFontSize(List<TextBlock> blocks) {
        List<Double> sizes = new ArrayList<>();
        for (TextBlock b : blocks) if (b.avgFontSize > 0) sizes.add(b.avgFontSize);
        if (sizes.isEmpty()) return 0;
        Collections.sort(sizes);
        return sizes.get(sizes.size() / 2);
    }

    static double maxOverlap(double x0, double y0, double x1, double y1,
                             List<TaggedRegion> regions) {
        double max = 0;
        double areaA = Math.max(0, (x1 - x0) * (y1 - y0));
        if (areaA <= 0) return 0;
        for (TaggedRegion t : regions) {
            double ix0 = Math.max(x0, t.x0);
            double iy0 = Math.max(y0, t.y0);
            double ix1 = Math.min(x1, t.x1);
            double iy1 = Math.min(y1, t.y1);
            if (ix1 <= ix0 || iy1 <= iy0) continue;
            double inter = (ix1 - ix0) * (iy1 - iy0);
            max = Math.max(max, inter / areaA);
        }
        return max;
    }

    /**
     * Expands an approximate Gemini bbox to include any text/image draw operator
     * that mostly overlaps it. Never shrinks — only grows. Clamped to page bounds.
     *
     * Why expand-only: Gemini's bboxes are often slightly tight on the right/bottom
     * edges (e.g. heading "Simmons" cut off as "Sim"). If we shrink to fit operators,
     * we risk dropping content that Gemini included on purpose. Expanding only
     * captures missed content without removing anything Gemini explicitly tagged.
     */
    static double[] expandBboxToContent(double x0, double y0, double x1, double y1,
                                        List<TextBlock> texts, List<ImageBlock> images,
                                        double pageW, double pageH) {
        double minX = x0, minY = y0, maxX = x1, maxY = y1;

        for (TextBlock tb : texts) {
            if (tb.x1 <= tb.x0 || tb.y1 <= tb.y0) continue;
            // If ≥60% of the operator's area sits inside the Gemini bbox, treat it
            // as belonging to this block and expand the bbox to include it fully.
            if (overlapFraction(tb.x0, tb.y0, tb.x1, tb.y1, x0, y0, x1, y1) >= 0.6) {
                if (tb.x0 < minX) minX = tb.x0;
                if (tb.y0 < minY) minY = tb.y0;
                if (tb.x1 > maxX) maxX = tb.x1;
                if (tb.y1 > maxY) maxY = tb.y1;
            }
        }
        for (ImageBlock ib : images) {
            if (ib.x1 <= ib.x0 || ib.y1 <= ib.y0) continue;
            if (overlapFraction(ib.x0, ib.y0, ib.x1, ib.y1, x0, y0, x1, y1) >= 0.6) {
                if (ib.x0 < minX) minX = ib.x0;
                if (ib.y0 < minY) minY = ib.y0;
                if (ib.x1 > maxX) maxX = ib.x1;
                if (ib.y1 > maxY) maxY = ib.y1;
            }
        }

        return new double[]{
            Math.max(0, minX), Math.max(0, minY),
            Math.min(pageW, maxX), Math.min(pageH, maxY)
        };
    }

    private static double overlapFraction(double ax0, double ay0, double ax1, double ay1,
                                          double bx0, double by0, double bx1, double by1) {
        double aArea = Math.max(0, (ax1 - ax0) * (ay1 - ay0));
        if (aArea <= 0) return 0;
        double ix0 = Math.max(ax0, bx0);
        double iy0 = Math.max(ay0, by0);
        double ix1 = Math.min(ax1, bx1);
        double iy1 = Math.min(ay1, by1);
        if (ix1 <= ix0 || iy1 <= iy0) return 0;
        return ((ix1 - ix0) * (iy1 - iy0)) / aArea;
    }

    /**
     * Returns the fraction of the candidate bbox [x0,y0,x1,y1] that is covered
     * by the union of all existing tagged regions.
     */
    static double totalCoveredFraction(double x0, double y0, double x1, double y1,
                                       List<TaggedRegion> regions) {
        double areaA = Math.max(0, (x1 - x0) * (y1 - y0));
        if (areaA <= 0) return 0;
        double covered = 0;
        for (TaggedRegion t : regions) {
            double ix0 = Math.max(x0, t.x0);
            double iy0 = Math.max(y0, t.y0);
            double ix1 = Math.min(x1, t.x1);
            double iy1 = Math.min(y1, t.y1);
            if (ix1 <= ix0 || iy1 <= iy0) continue;
            covered += (ix1 - ix0) * (iy1 - iy0);
        }
        return Math.min(1.0, covered / areaA);
    }
}
