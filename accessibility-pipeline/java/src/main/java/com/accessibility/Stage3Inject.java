package com.accessibility;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.itextpdf.io.source.ByteArrayOutputStream;
import com.itextpdf.kernel.pdf.PdfArray;
import com.itextpdf.kernel.pdf.PdfDictionary;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfIndirectReference;
import com.itextpdf.kernel.pdf.PdfName;
import com.itextpdf.kernel.pdf.PdfNumber;
import com.itextpdf.kernel.pdf.PdfObject;
import com.itextpdf.kernel.pdf.PdfPage;
import com.itextpdf.kernel.pdf.PdfReader;
import com.itextpdf.kernel.pdf.PdfResources;
import com.itextpdf.kernel.pdf.WriterProperties;
import com.itextpdf.kernel.pdf.PdfStream;
import com.itextpdf.kernel.pdf.PdfString;
import com.itextpdf.kernel.pdf.PdfWriter;
import com.itextpdf.kernel.geom.Rectangle;
import com.itextpdf.kernel.pdf.tagging.PdfStructElem;
import com.itextpdf.kernel.pdf.tagging.StandardRoles;
import com.itextpdf.kernel.pdf.tagutils.TagReference;
import com.itextpdf.kernel.pdf.tagutils.TagTreePointer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.accessibility.PipelineModels.PipelinePaths;
import com.accessibility.PipelineModels.PlanItem;
import com.accessibility.PipelineModels.TaggedRegion;

/**
 * Stage 3: Surgical content-stream injection.
 * Reads the tag plan, walks each page's operators, assigns ops to plan items,
 * inserts BDC/EMC markers and struct tree elements.
 */
class Stage3Inject {

    static void stage3Inject(PipelinePaths paths) throws IOException {
        System.out.println("\n[Stage 3] Surgical injection");
        ObjectMapper om = new ObjectMapper();
        PlanItem[] arr = om.readValue(paths.tagPlanJson.toFile(), PlanItem[].class);
        List<PlanItem> plan = new ArrayList<>(Arrays.asList(arr));
        if (plan.isEmpty()) {
            Files.copy(paths.inputPdf, paths.injectedPdf, StandardCopyOption.REPLACE_EXISTING);
            System.out.println("  Plan empty — copied input as-is");
            return;
        }

        try (PdfReader reader = new PdfReader(paths.inputPdf.toString());
             PdfWriter writer = new PdfWriter(paths.injectedPdf.toString(), new WriterProperties().setFullCompressionMode(false));
             PdfDocument doc  = new PdfDocument(reader, writer)) {

            doc.setTagged();  // no-op if already tagged; preserves existing tree

            Map<Integer, List<PlanItem>> byPage = new TreeMap<>();
            for (PlanItem it : plan) byPage.computeIfAbsent(it.page, k -> new ArrayList<>()).add(it);

            // Sort each page's items by reading order BEFORE Phase 2 computes operator assignments.
            // assignment[opIdx] = index-into-items, so the items list must not change order after this.
            for (List<PlanItem> pageItems : byPage.values()) {
                pageItems.sort((a, b) -> {
                    if (a.readingOrder != null && b.readingOrder != null)
                        return Integer.compare(a.readingOrder, b.readingOrder);
                    if (a.readingOrder != null) return -1;
                    if (b.readingOrder != null) return 1;
                    return Double.compare(b.bbox[3], a.bbox[3]);
                });
                mergeFragmentaryPItems(pageItems);
            }

            // Phase 1 (sequential): read raw content bytes + resources per page.
            // Must be sequential — iText PdfDocument reads are not thread-safe.
            Map<Integer, byte[]> contentBytesMap = new LinkedHashMap<>();
            Map<Integer, com.itextpdf.kernel.pdf.PdfResources> resourcesMap = new LinkedHashMap<>();
            for (int pageNum : byPage.keySet()) {
                PdfPage page = doc.getPage(pageNum);
                contentBytesMap.put(pageNum, page.getContentBytes());
                resourcesMap.put(pageNum, ContentStreamWalker.safePageResources(page));
            }

            // Phase 2 (SEQUENTIAL): parse operators + compute ranges.
            // Previously parallel, but computeOpAssignments -> Do handler drills into
            // Form XObjects via res.getResource() + xStream.getBytes(), which touches
            // iText's shared PdfStream object graph. iText PdfStream is not thread-safe;
            // concurrent getBytes() on Form XObjects caused non-deterministic corruption
            // of the underlying stream objects (some X* on pages 2/3/7/13 came out as
            // Name/String/Dict garbage at save time, blanking those pages in Acrobat).
            // See known_bugs_and_gotchas.md #8 before re-enabling parallelism here.
            Map<Integer, List<List<PdfObject>>> opsMap        = new LinkedHashMap<>();
            Map<Integer, int[]>                 assignmentMap  = new LinkedHashMap<>();

            for (Map.Entry<Integer, List<PlanItem>> e : byPage.entrySet()) {
                int pageNum = e.getKey();
                List<PlanItem> items = e.getValue();
                byte[] bytes = contentBytesMap.get(pageNum);
                com.itextpdf.kernel.pdf.PdfResources res = resourcesMap.get(pageNum);
                try {
                    List<List<PdfObject>> ops = ContentStreamWalker.parseOperators(bytes, res);
                    synthesizeMissingLineItems(ops, items);
                    mergeFragmentaryPItems(items);
                    int[] assignment = computeOpAssignments(ops, items, res);
                    opsMap.put(pageNum, ops);
                    assignmentMap.put(pageNum, assignment);
                } catch (Exception ex) {
                    System.err.println("  [stage3 precompute err p" + pageNum + "] " + ex.getMessage());
                }
            }

            // Phase 3 (sequential): MCID allocation + stream write — requires iText doc.
            for (Map.Entry<Integer, List<PlanItem>> e : byPage.entrySet()) {
                int pageNum = e.getKey();
                List<PlanItem> items = e.getValue();
                PdfPage page = doc.getPage(pageNum);

                List<List<PdfObject>> ops = opsMap.get(pageNum);
                int[] assignment = assignmentMap.get(pageNum);
                if (ops == null || assignment == null) {
                    System.out.printf("  page %d: skipped (precompute failed)%n", pageNum);
                    continue;
                }

                // If every item on this page is existing-only, nothing new to inject —
                // skip completely to avoid adding an empty struct element and unnecessarily
                // replacing the content stream on already-tagged pages.
                boolean allExisting = true;
                for (PlanItem it : items) { if (!it.isExistingOnly) { allExisting = false; break; } }
                if (allExisting) {
                    System.out.printf("  page %d: all items existing — skipped%n", pageNum);
                    continue;
                }

                injectPageFromPrecomputed(doc, page, pageNum, items, ops, assignment);
            }

            // Sort struct tree for partially-tagged pages while doc is still open.
            sortStructByPlanOrder(doc, byPage);
        }

        System.out.println("  Output: " + paths.injectedPdf);
    }

    /**
     * Reorders the struct tree root's top-level /K array by page number using a
     * stable sort.
     */
    static void reorderStructTreeByPage(PdfDocument doc, @SuppressWarnings("unused") Object unused) {
        try {
            if (doc.getStructTreeRoot() == null) return;
            PdfDictionary root = doc.getStructTreeRoot().getPdfObject();

            PdfDictionary container = root;
            com.itextpdf.kernel.pdf.PdfArray rootKids = root.getAsArray(PdfName.K);
            if (rootKids != null && rootKids.size() == 1) {
                PdfObject only = rootKids.get(0);
                if (only instanceof com.itextpdf.kernel.pdf.PdfIndirectReference)
                    only = ((com.itextpdf.kernel.pdf.PdfIndirectReference) only).getRefersTo(true);
                if (only instanceof PdfDictionary) {
                    PdfName s = ((PdfDictionary) only).getAsName(PdfName.S);
                    if (s != null && ("Document".equals(s.getValue()) || "Part".equals(s.getValue()))) {
                        container = (PdfDictionary) only;
                    }
                }
            }

            com.itextpdf.kernel.pdf.PdfArray kids = container.getAsArray(PdfName.K);
            if (kids == null || kids.size() <= 1) return;

            List<PdfObject> kidList = new ArrayList<>();
            for (int i = 0; i < kids.size(); i++) kidList.add(kids.get(i));

            kidList.sort((a, b) -> Integer.compare(
                firstPageOfStructElem(a, doc),
                firstPageOfStructElem(b, doc)));

            com.itextpdf.kernel.pdf.PdfArray reordered = new com.itextpdf.kernel.pdf.PdfArray();
            for (PdfObject kid : kidList) reordered.add(kid);
            container.put(PdfName.K, reordered);

            System.out.println("  Struct tree kids reordered by page (" + kidList.size() + " elements)");
        } catch (Exception e) {
            System.err.println("  [warn] reorderStructTree: " + e.getMessage());
        }
    }

    /**
     * For pages with multiple top-level Part elements, merges all children into the
     * first Part, sorts combined children by visual position, and removes empty Parts.
     */
    static int mergeAndSortPageParts(PdfDocument doc) {
        try {
            if (doc.getStructTreeRoot() == null) return 0;
            PdfDictionary root = doc.getStructTreeRoot().getPdfObject();

            PdfDictionary container = root;
            PdfArray rootKids = root.getAsArray(PdfName.K);
            if (rootKids != null && rootKids.size() == 1) {
                PdfObject only = rootKids.get(0);
                if (only instanceof PdfIndirectReference)
                    only = ((PdfIndirectReference) only).getRefersTo(true);
                if (only instanceof PdfDictionary) {
                    PdfName s = ((PdfDictionary) only).getAsName(PdfName.S);
                    if (s != null && ("Document".equals(s.getValue()) || "Part".equals(s.getValue())))
                        container = (PdfDictionary) only;
                }
            }

            PdfArray kidsArray = container.getAsArray(PdfName.K);
            if (kidsArray == null || kidsArray.size() <= 1) return 0;

            List<PdfObject> rawKids = new ArrayList<>();
            for (int i = 0; i < kidsArray.size(); i++) rawKids.add(kidsArray.get(i));

            // Group kid indices by page number
            Map<Integer, List<Integer>> indicesByPage = new LinkedHashMap<>();
            for (int i = 0; i < rawKids.size(); i++) {
                int pg = firstPageOfStructElem(rawKids.get(i), doc);
                indicesByPage.computeIfAbsent(pg, k -> new ArrayList<>()).add(i);
            }

            int mergedPages = 0;
            Set<Integer> indicesToRemove = new java.util.HashSet<>();

            for (Map.Entry<Integer, List<Integer>> entry : indicesByPage.entrySet()) {
                int pageNum = entry.getKey();
                List<Integer> indices = entry.getValue();
                if (indices.size() <= 1) continue;

                // Resolve Part dicts
                List<PdfDictionary> partDicts = new ArrayList<>();
                for (int idx : indices) {
                    PdfObject raw = rawKids.get(idx);
                    if (raw instanceof PdfIndirectReference)
                        raw = ((PdfIndirectReference) raw).getRefersTo(true);
                    if (raw instanceof PdfDictionary) partDicts.add((PdfDictionary) raw);
                }
                if (partDicts.size() <= 1) continue;

                // Collect all children from every Part for this page
                PdfDictionary primary = partDicts.get(0);
                List<PdfObject> allChildren = new ArrayList<>();
                for (PdfDictionary part : partDicts) {
                    PdfObject kObj = part.get(PdfName.K);
                    if (kObj instanceof PdfIndirectReference)
                        kObj = ((PdfIndirectReference) kObj).getRefersTo(true);
                    if (kObj instanceof PdfArray) {
                        PdfArray partKids = (PdfArray) kObj;
                        for (int i = 0; i < partKids.size(); i++) allChildren.add(partKids.get(i));
                    } else if (kObj instanceof PdfDictionary || kObj instanceof PdfNumber) {
                        allChildren.add(kObj);
                    }
                }

                // Update /P on each child to point to the primary Part
                PdfIndirectReference primaryRef = primary.getIndirectReference();
                if (primaryRef != null) {
                    for (PdfObject child : allChildren) {
                        PdfObject resolved = child;
                        if (resolved instanceof PdfIndirectReference)
                            resolved = ((PdfIndirectReference) resolved).getRefersTo(true);
                        if (resolved instanceof PdfDictionary)
                            ((PdfDictionary) resolved).put(PdfName.P, primaryRef);
                    }
                }

                // Build MCID->bbox map and page width for sorting
                Map<Integer, double[]> mcidMap;
                try {
                    mcidMap = (pageNum >= 1 && pageNum <= doc.getNumberOfPages())
                        ? Stage4AltText.buildMcidBboxMap(doc.getPage(pageNum)) : Collections.emptyMap();
                } catch (Exception e) { mcidMap = Collections.emptyMap(); }

                double pageW = 612.0;
                try {
                    Rectangle mb = doc.getPage(pageNum).getMediaBox();
                    if (mb != null) pageW = mb.getWidth();
                } catch (Exception ignored) {}

                // Sort merged children by visual position
                sortChildrenByVisualPosition(allChildren, mcidMap, pageW);

                // Write sorted children to primary Part
                PdfArray newKids = new PdfArray();
                for (PdfObject child : allChildren) newKids.add(child);
                primary.put(PdfName.K, newKids);

                // Mark secondary Parts for removal from container
                for (int i = 1; i < indices.size(); i++) indicesToRemove.add(indices.get(i));
                mergedPages++;
            }

            if (!indicesToRemove.isEmpty()) {
                PdfArray updatedKids = new PdfArray();
                for (int i = 0; i < rawKids.size(); i++) {
                    if (!indicesToRemove.contains(i)) updatedKids.add(rawKids.get(i));
                }
                container.put(PdfName.K, updatedKids);
            }

            return mergedPages;
        } catch (Exception e) {
            System.err.println("  [warn] mergeAndSortPageParts: " + e.getMessage());
            return 0;
        }
    }

    /**
     * Zone-based visual sort for struct element children.
     */
    static void sortChildrenByVisualPosition(
            List<PdfObject> children, Map<Integer, double[]> mcidMap, double pageW) {
        if (children.size() <= 1) return;

        // Derive bbox for each child via its MCIDs
        List<double[]> bboxes = new ArrayList<>(children.size());
        for (PdfObject child : children) {
            PdfObject resolved = child;
            if (resolved instanceof PdfIndirectReference)
                resolved = ((PdfIndirectReference) resolved).getRefersTo(true);
            double[] bbox = null;
            if (resolved instanceof PdfDictionary) {
                List<Integer> mcids = new ArrayList<>();
                Stage4AltText.collectMcidsInSubtree((PdfDictionary) resolved, mcids);
                if (!mcids.isEmpty()) {
                    double x0 = Double.POSITIVE_INFINITY, y0 = Double.POSITIVE_INFINITY;
                    double x1 = Double.NEGATIVE_INFINITY, y1 = Double.NEGATIVE_INFINITY;
                    for (int m : mcids) {
                        double[] b = mcidMap.get(m);
                        if (b == null) continue;
                        x0 = Math.min(x0, b[0]); y0 = Math.min(y0, b[1]);
                        x1 = Math.max(x1, b[2]); y1 = Math.max(y1, b[3]);
                    }
                    if (x0 < x1) bbox = new double[]{x0, y0, x1, y1};
                }
            }
            bboxes.add(bbox);
        }

        // Separate indices with/without bbox
        List<Integer> located = new ArrayList<>(), unlocated = new ArrayList<>();
        for (int i = 0; i < children.size(); i++) {
            if (bboxes.get(i) != null) located.add(i); else unlocated.add(i);
        }
        if (located.isEmpty()) return;

        // Sort located elements by Y descending (high Y = top of page in PDF coords)
        located.sort((a, b) -> Double.compare(bboxes.get(b)[3], bboxes.get(a)[3]));

        double midX = pageW / 2.0;
        double spanThreshold = pageW * 0.55;

        // Build zones: spanning elements start a new zone of their own
        List<List<Integer>> zones = new ArrayList<>();
        List<Integer> currentZone = new ArrayList<>();
        for (int idx : located) {
            double[] bb = bboxes.get(idx);
            if ((bb[2] - bb[0]) > spanThreshold) {
                if (!currentZone.isEmpty()) { zones.add(currentZone); currentZone = new ArrayList<>(); }
                List<Integer> z = new ArrayList<>(); z.add(idx); zones.add(z);
            } else {
                currentZone.add(idx);
            }
        }
        if (!currentZone.isEmpty()) zones.add(currentZone);

        // Sort each multi-element zone into left column then right column
        List<Integer> sortedIndices = new ArrayList<>();
        Comparator<Integer> topDown = (a, b) -> Double.compare(bboxes.get(b)[3], bboxes.get(a)[3]);
        for (List<Integer> zone : zones) {
            if (zone.size() == 1) { sortedIndices.add(zone.get(0)); continue; }
            List<Integer> left = new ArrayList<>(), right = new ArrayList<>();
            for (int idx : zone) {
                if (bboxes.get(idx)[0] < midX) left.add(idx); else right.add(idx);
            }
            left.sort(topDown); right.sort(topDown);
            sortedIndices.addAll(left); sortedIndices.addAll(right);
        }
        sortedIndices.addAll(unlocated);

        // Reorder children list in place
        List<PdfObject> snapshot = new ArrayList<>(children);
        children.clear();
        for (int idx : sortedIndices) children.add(snapshot.get(idx));
    }

    /**
     * Returns the first (lowest) 1-based page number of a struct element.
     */
    static int firstPageOfStructElem(PdfObject obj, PdfDocument doc) {
        if (obj instanceof com.itextpdf.kernel.pdf.PdfIndirectReference)
            obj = ((com.itextpdf.kernel.pdf.PdfIndirectReference) obj).getRefersTo(true);
        if (!(obj instanceof PdfDictionary)) return Integer.MAX_VALUE;
        try {
            com.itextpdf.kernel.pdf.tagging.PdfStructElem elem =
                new com.itextpdf.kernel.pdf.tagging.PdfStructElem((PdfDictionary) obj);
            return firstPageOfStructElemHelper(elem, doc, 0);
        } catch (Exception e) {
            return Integer.MAX_VALUE;
        }
    }

    static int firstPageOfStructElemHelper(
            com.itextpdf.kernel.pdf.tagging.PdfStructElem elem, PdfDocument doc, int depth) {
        if (depth > 10) return Integer.MAX_VALUE;
        PdfDictionary pgDict = elem.getPdfObject().getAsDictionary(PdfName.Pg);
        if (pgDict != null) {
            int n = doc.getPageNumber(pgDict);
            if (n > 0) return n;
        }
        java.util.List<com.itextpdf.kernel.pdf.tagging.IStructureNode> kids = elem.getKids();
        if (kids == null) return Integer.MAX_VALUE;
        int min = Integer.MAX_VALUE;
        for (com.itextpdf.kernel.pdf.tagging.IStructureNode kid : kids) {
            int p = Integer.MAX_VALUE;
            if (kid instanceof com.itextpdf.kernel.pdf.tagging.PdfStructElem) {
                p = firstPageOfStructElemHelper(
                    (com.itextpdf.kernel.pdf.tagging.PdfStructElem) kid, doc, depth + 1);
            } else if (kid instanceof com.itextpdf.kernel.pdf.tagging.PdfMcr) {
                PdfDictionary mcrPg = ((com.itextpdf.kernel.pdf.tagging.PdfMcr) kid).getPageObject();
                if (mcrPg != null) p = doc.getPageNumber(mcrPg);
            }
            if (p < min) min = p;
        }
        return min;
    }

    /** Rewrite one page's content stream and append matching struct elements. */
    static void injectPage(PdfDocument doc, PdfPage page, int pageNum, List<PlanItem> items)
            throws IOException {
        byte[] contentBytes = page.getContentBytes();
        List<List<PdfObject>> ops = ContentStreamWalker.parseOperators(contentBytes, ContentStreamWalker.safePageResources(page));
        int[] assignment = computeOpAssignments(ops, items, ContentStreamWalker.safePageResources(page));
        injectPageFromPrecomputed(doc, page, pageNum, items, ops, assignment);
    }

    static void injectPageFromPrecomputed(PdfDocument doc, PdfPage page, int pageNum,
            List<PlanItem> items, List<List<PdfObject>> ops, int[] assignment)
            throws IOException {

        // Determine which items have at least one assigned operator
        boolean[] active = new boolean[items.size()];
        for (int opIdx = 0; opIdx < assignment.length; opIdx++) {
            int it = assignment[opIdx];
            if (it >= 0) active[it] = true;
        }

        // Skip entirely if no new (non-existing) item has any matched operators.
        // Without this guard we would write an empty PART struct element, which
        // Adobe shows as a tag with no associated content.
        boolean anyNewActive = false;
        for (int idx = 0; idx < items.size(); idx++) {
            if (!items.get(idx).isExistingOnly && active[idx]) { anyNewActive = true; break; }
        }
        if (!anyNewActive) {
            System.out.printf("  page %d: no operators matched — injection skipped%n", pageNum);
            return;
        }

        // Detect paragraph breaks WITHIN an item's contiguous op run so we force a
        // new BDC block at each break. Without this, Gemini's over-broad P bboxes
        // (one bbox for multiple paragraphs) collapse to a single BDC block = a
        // single <P> tag containing every paragraph.
        boolean[] paragraphStart = detectParagraphStartOps(ops, items, assignment);
        // Simulate the serializer once to know how many distinct BDC blocks each
        // plan item will need. The serializer closes our BDC on q/Q/Do boundaries
        // and re-opens it on the next assignable op — every re-open needs its OWN
        // MCID (Adobe rejects duplicate MCIDs in one page).
        int[] bdcBlockCounts = countBdcBlocksPerItem(ops, items, assignment, paragraphStart);
        // Per-item, per-block (y, minX). Used to detect paragraph boundaries inside
        // one P item so we can split it into multiple sibling <P> struct elements.
        // The content stream is unchanged — only how MCIDs are grouped in the
        // struct tree differs, which keeps rendering safe.
        Map<Integer, List<double[]>> blockPositions = computeBlockPositions(ops, items, assignment, paragraphStart);

        // For each plan item, allocate one MCID *per BDC block* via TagTreePointer.
        // All MCIDs for the same plan item get linked to the same struct element.
        TagTreePointer tp = new TagTreePointer(doc);
        tp.setPageForTagging(page);
        tp.addTag(StandardRoles.PART);

        int items_injected = 0;
        int[][] mcids = new int[items.size()][];
        for (int k = 0; k < items.size(); k++) mcids[k] = new int[0];

        int i = 0;
        while (i < items.size()) {
            PlanItem it = items.get(i);
            if (it.isExistingOnly) { i++; continue; }
            if (!active[i]) {
                System.out.printf("    [p%d] MISSED tag=%-8s bbox=[%.0f,%.0f,%.0f,%.0f]%n",
                    pageNum, it.pdfTag, it.bbox[0], it.bbox[1], it.bbox[2], it.bbox[3]);
                i++; continue;
            }
            if ("LI".equals(it.pdfTag)) {
                tp.addTag(StandardRoles.L);
                while (i < items.size() && "LI".equals(items.get(i).pdfTag) && active[i]) {
                    tp.addTag(StandardRoles.LI);
                    tp.addTag(StandardRoles.LBODY);
                    int need = Math.max(1, bdcBlockCounts[i]);
                    mcids[i] = new int[need];
                    for (int m = 0; m < need; m++) mcids[i][m] = ContentStreamWalker.obtainMcid(tp);
                    tp.moveToParent();
                    tp.moveToParent();
                    items_injected++;
                    i++;
                }
                tp.moveToParent();
            } else {
                if (it.isArtifact || "Artifact".equals(it.pdfTag)) {
                    mcids[i] = new int[0];
                } else if (bdcBlockCounts[i] > 0) {
                    int need = bdcBlockCounts[i];
                    mcids[i] = new int[need];
                    allocateMcidsSplittingParagraphs(tp, it, need, mcids[i],
                        blockPositions.get(i), false);
                }
                items_injected++;
                i++;
            }
        }
        tp.moveToParent();

        // Build new content stream bytes with BDC/EMC inserted
        byte[] newBytes = serializeWithAssignments(ops, items, assignment, mcids, paragraphStart);

        // Replace page content stream
        page.put(PdfName.Contents, new PdfStream(newBytes));
        System.out.printf("  page %d: %d items injected%n", pageNum, items_injected);
    }

    /**
     * Walk operators with graphics-state simulation. For each Tj/Do operator,
     * assign it to the best-matching plan item.
     */
    /**
     * Detect visual text lines that fall inside no plan item's own bbox — the
     * signature of a Gemini classification gap on dense list/TOC pages, where
     * roughly every other line gets no plan item at all. Without this, such a
     * line's operators get silently absorbed into a neighboring item via
     * findNearestItemFallback, merging two visually distinct lines into one tag.
     * Synthesizes a sibling plan item (role cloned from the nearest same-column
     * neighbor) for each orphaned line and splices it into `items` at the
     * correct position, since list order determines struct-tree order.
     * Must run BEFORE computeOpAssignments so synthesized items are considered.
     */
    static void synthesizeMissingLineItems(List<List<PdfObject>> ops, List<PlanItem> items) {
        List<double[]> pts = collectTopLevelTextPoints(ops);
        if (pts.isEmpty()) return;

        // Cluster points into visual lines by y-proximity (top to bottom).
        pts.sort((a, b) -> Double.compare(b[1], a[1]));
        List<double[]> lines = new ArrayList<>(); // {minX, y}
        int i = 0;
        while (i < pts.size()) {
            double y0 = pts.get(i)[1];
            double minX = pts.get(i)[0];
            int j = i + 1;
            while (j < pts.size() && Math.abs(pts.get(j)[1] - y0) < 1.5) {
                minX = Math.min(minX, pts.get(j)[0]);
                j++;
            }
            lines.add(new double[]{minX, y0});
            i = j;
        }

        for (double[] line : lines) {
            double x = line[0], y = line[1];
            if (findBestItemForPointInternal(items, x, y, false) >= 0) continue; // already covered

            // Find where this line belongs in reading order: the first item whose
            // vertical midpoint is at or below the line marks the insertion point.
            int insertIdx = 0;
            while (insertIdx < items.size()) {
                double[] b = items.get(insertIdx).bbox;
                double mid = (b[1] + b[3]) / 2.0;
                if (mid <= y) break;
                insertIdx++;
            }

            // Prefer cloning the role of the NEXT item in reading order over the
            // PREVIOUS one: an orphaned line is almost always a sibling of the list
            // item that follows it, whereas the item right above it may be a
            // higher-level heading (e.g. gap is "2.4.1", prev is heading "2.4",
            // next is sibling "2.4.2" — cloning "2.4" would wrongly promote the
            // orphan to a heading). Skip existingOnly items (no usable tag/bbox)
            // and require horizontal plausibility using the same window the real
            // matcher uses (padL=40, padR=18), not an ad-hoc column threshold.
            PlanItem neighbor = null;
            for (int k = insertIdx; k < items.size() && neighbor == null; k++) {
                neighbor = plausibleNeighbor(items.get(k), x);
            }
            if (neighbor == null) {
                for (int k = insertIdx - 1; k >= 0 && neighbor == null; k--) {
                    neighbor = plausibleNeighbor(items.get(k), x);
                }
            }
            if (neighbor == null) continue; // no reasonable neighbor — leave to existing fallback

            double[] nbBbox = neighbor.bbox;
            double height = nbBbox[3] - nbBbox[1];
            if (height < 4 || height > 20) height = 11.0;
            double margin = Math.max(3.0, height / 2.0);

            PlanItem synth = new PlanItem();
            synth.page = neighbor.page;
            synth.bbox = new double[]{nbBbox[0], y - margin, nbBbox[2], y + margin};
            synth.pdfTag = neighbor.pdfTag;
            synth.level = neighbor.level;
            synth.fontSize = neighbor.fontSize;

            items.add(insertIdx, synth);
        }
    }

    /**
     * Merge tiny fragmentary P items (<= 15pt tall, ~1 line) into a vertically-
     * adjacent, horizontally-aligned P neighbor. Fixes the case where Gemini
     * splits one paragraph into two plan items — a big P for most of it plus a
     * separate 1-line P for the first or last line. Without this the extracted
     * paragraph gets tagged as two <P>s.
     *
     * Runs BEFORE Phase 2 assignment so the merged bbox drives assignment normally.
     */
    static void mergeFragmentaryPItems(List<PlanItem> items) {
        // Walk pairs of consecutive items in list (reading) order. If one is a
        // small P and the other is a P immediately above/below with matching x
        // range, absorb the small one into the bigger one.
        for (int i = items.size() - 1; i > 0; i--) {
            PlanItem cur = items.get(i);
            PlanItem prev = items.get(i - 1);
            if (cur.isExistingOnly || prev.isExistingOnly) continue;
            if (!"P".equals(cur.pdfTag) || !"P".equals(prev.pdfTag)) continue;
            double curH  = cur.bbox[3]  - cur.bbox[1];
            double prevH = prev.bbox[3] - prev.bbox[1];
            boolean curIsFragment  = curH  <= 15.0 && curH  > 0;
            boolean prevIsFragment = prevH <= 15.0 && prevH > 0;
            if (!curIsFragment && !prevIsFragment) continue;
            // Vertical adjacency: prev sits above cur — allow small overlap or gap.
            double gap = prev.bbox[1] - cur.bbox[3];
            if (gap < -3.0 || gap > 6.0) continue;
            // Horizontal alignment: x extents must be nearly identical (same column).
            if (Math.abs(cur.bbox[0] - prev.bbox[0]) > 10) continue;
            if (Math.abs(cur.bbox[2] - prev.bbox[2]) > 20) continue;
            // Merge cur into prev (bigger). Choose the taller one as anchor.
            PlanItem anchor  = prevH >= curH ? prev : cur;
            PlanItem swallow = anchor == prev ? cur : prev;
            anchor.bbox[0] = Math.min(anchor.bbox[0], swallow.bbox[0]);
            anchor.bbox[1] = Math.min(anchor.bbox[1], swallow.bbox[1]);
            anchor.bbox[2] = Math.max(anchor.bbox[2], swallow.bbox[2]);
            anchor.bbox[3] = Math.max(anchor.bbox[3], swallow.bbox[3]);
            items.remove(anchor == prev ? i : i - 1);
        }
    }

    /** Return `it` if it's a usable, horizontally-plausible neighbor for a line at x, else null. */
    private static PlanItem plausibleNeighbor(PlanItem it, double x) {
        if (it.isExistingOnly) return null;
        double[] b = it.bbox;
        if (b[2] - b[0] < 1 || b[3] - b[1] < 1) return null;
        if (x < b[0] - 40 || x > b[2] + 18) return null;
        return it;
    }

    /** Walk a page's operators and return the effective (x,y) text-origin point of every top-level Tj/TJ/'/" op. */
    private static List<double[]> collectTopLevelTextPoints(List<List<PdfObject>> ops) {
        List<double[]> pts = new ArrayList<>();
        java.util.Deque<double[]> ctmStack = new java.util.ArrayDeque<>();
        ctmStack.push(new double[]{1,0,0,1,0,0});
        double[] tm = {1,0,0,1,0,0};
        double[] tlm = {1,0,0,1,0,0};
        double textLeading = 0;
        int existingDepth = 0;

        for (List<PdfObject> op : ops) {
            String name = ((com.itextpdf.kernel.pdf.PdfLiteral) op.get(op.size() - 1)).toString();
            int n = op.size() - 1;
            switch (name) {
                case "BDC": case "BMC": existingDepth++; break;
                case "EMC": if (existingDepth > 0) existingDepth--; break;
                case "q": ctmStack.push(ctmStack.peek().clone()); break;
                case "Q": if (ctmStack.size() > 1) ctmStack.pop(); break;
                case "cm":
                    if (n == 6) {
                        double[] m = new double[6];
                        for (int k = 0; k < 6; k++) m[k] = ContentStreamWalker.asDouble(op.get(k));
                        ctmStack.push(ContentStreamWalker.matMult(m, ctmStack.pop()));
                    }
                    break;
                case "BT":
                    tm = new double[]{1,0,0,1,0,0};
                    tlm = tm.clone();
                    break;
                case "Tm":
                    if (n == 6) {
                        for (int k = 0; k < 6; k++) tm[k] = ContentStreamWalker.asDouble(op.get(k));
                        tlm = tm.clone();
                    }
                    break;
                case "Td": case "TD":
                    if (n == 2) {
                        if ("TD".equals(name)) textLeading = -ContentStreamWalker.asDouble(op.get(1));
                        double[] tr = {1,0,0,1, ContentStreamWalker.asDouble(op.get(0)), ContentStreamWalker.asDouble(op.get(1))};
                        tlm = ContentStreamWalker.matMult(tr, tlm);
                        tm = tlm.clone();
                    }
                    break;
                case "TL":
                    if (n == 1) textLeading = ContentStreamWalker.asDouble(op.get(0));
                    break;
                case "T*": {
                    double[] tr = {1,0,0,1, 0, -textLeading};
                    tlm = ContentStreamWalker.matMult(tr, tlm);
                    tm = tlm.clone();
                    break;
                }
                case "Tj": case "TJ": {
                    if (existingDepth == 0) {
                        double[] eff = ContentStreamWalker.matMult(tm, ctmStack.peek());
                        pts.add(new double[]{eff[4], eff[5]});
                    }
                    break;
                }
                case "'": case "\"": {
                    double[] tr = {1,0,0,1, 0, -textLeading};
                    tlm = ContentStreamWalker.matMult(tr, tlm);
                    tm = tlm.clone();
                    if (existingDepth == 0) {
                        double[] eff = ContentStreamWalker.matMult(tm, ctmStack.peek());
                        pts.add(new double[]{eff[4], eff[5]});
                    }
                    break;
                }
                default: break;
            }
        }
        return pts;
    }

    static int[] computeOpAssignments(List<List<PdfObject>> ops, List<PlanItem> items,
            com.itextpdf.kernel.pdf.PdfResources res) {
        int[] assignment = new int[ops.size()];
        Arrays.fill(assignment, -1);
        double[] ctm = {1,0,0,1,0,0};
        java.util.Deque<double[]> ctmStack = new java.util.ArrayDeque<>();
        ctmStack.push(ctm.clone());
        double[] tm = {1,0,0,1,0,0};
        double[] tlm = {1,0,0,1,0,0};
        double textLeading = 0;
        // Track depth of existing BDC/BMC markers from the original stream.
        // Operators inside these are already tagged — assigning them to new plan items
        // would create struct elements whose MCID never appears in the output stream.
        int existingDepth = 0;

        for (int idx = 0; idx < ops.size(); idx++) {
            List<PdfObject> op = ops.get(idx);
            String name = ((com.itextpdf.kernel.pdf.PdfLiteral) op.get(op.size() - 1)).toString();
            int n = op.size() - 1;
            switch (name) {
                case "BDC": case "BMC": existingDepth++; break;
                case "EMC": if (existingDepth > 0) existingDepth--; break;
                case "q": ctmStack.push(ctmStack.peek().clone()); break;
                case "Q": if (ctmStack.size() > 1) ctmStack.pop(); break;
                case "cm":
                    if (n == 6) {
                        double[] m = new double[6];
                        for (int k = 0; k < 6; k++) m[k] = ContentStreamWalker.asDouble(op.get(k));
                        ctmStack.push(ContentStreamWalker.matMult(m, ctmStack.pop()));
                    }
                    break;
                case "BT":
                    tm = new double[]{1,0,0,1,0,0};
                    tlm = tm.clone();
                    break;
                case "Tm":
                    if (n == 6) {
                        for (int k = 0; k < 6; k++) tm[k] = ContentStreamWalker.asDouble(op.get(k));
                        tlm = tm.clone();
                    }
                    break;
                case "Td": case "TD":
                    if (n == 2) {
                        if ("TD".equals(name)) textLeading = -ContentStreamWalker.asDouble(op.get(1));
                        double[] tr = {1,0,0,1, ContentStreamWalker.asDouble(op.get(0)), ContentStreamWalker.asDouble(op.get(1))};
                        tlm = ContentStreamWalker.matMult(tr, tlm);
                        tm = tlm.clone();
                    }
                    break;
                case "TL":
                    if (n == 1) textLeading = ContentStreamWalker.asDouble(op.get(0));
                    break;
                case "T*": {
                    double[] tr = {1,0,0,1, 0, -textLeading};
                    tlm = ContentStreamWalker.matMult(tr, tlm);
                    tm = tlm.clone();
                    break;
                }
                case "Tj": case "TJ": {
                    if (existingDepth == 0) {
                        double[] eff = ContentStreamWalker.matMult(tm, ctmStack.peek());
                        assignment[idx] = findBestItemForPoint(items, eff[4], eff[5]);
                        // Small fallback (20pt): catch operators just outside a bbox edge
                        // due to loose Gemini estimates. 80pt was too aggressive (pulled
                        // in unrelated decorative content); 20pt is tight enough to only
                        // rescue clearly-associated boundary operators.
                        if (assignment[idx] < 0)
                            assignment[idx] = findNearestItemFallback(items, eff[4], eff[5], 20.0);
                    }
                    break;
                }
                case "'": case "\"": {
                    // ' and " each imply a T* before showing text
                    double[] tr = {1,0,0,1, 0, -textLeading};
                    tlm = ContentStreamWalker.matMult(tr, tlm);
                    tm = tlm.clone();
                    if (existingDepth == 0) {
                        double[] eff = ContentStreamWalker.matMult(tm, ctmStack.peek());
                        assignment[idx] = findBestItemForPoint(items, eff[4], eff[5]);
                        if (assignment[idx] < 0)
                            assignment[idx] = findNearestItemFallback(items, eff[4], eff[5], 20.0);
                    }
                    break;
                }
                case "Do": {
                    if (existingDepth > 0) break;
                    double[] c = ctmStack.peek();
                    if (n >= 1 && op.get(0) instanceof PdfName) {
                        try {
                            PdfDictionary xobjs = res.getResource(PdfName.XObject);
                            if (xobjs != null) {
                                PdfObject xref = xobjs.get((PdfName) op.get(0));
                                if (xref instanceof PdfIndirectReference)
                                    xref = ((PdfIndirectReference) xref).getRefersTo(true);
                                if (xref instanceof PdfStream) {
                                    PdfStream xStream = (PdfStream) xref;
                                    if (PdfName.Form.equals(xStream.getAsName(PdfName.Subtype))) {
                                        double[] formCtm = c.clone();
                                        PdfArray mat = xStream.getAsArray(PdfName.Matrix);
                                        if (mat != null && mat.size() == 6) {
                                            double[] fm = new double[6];
                                            for (int k = 0; k < 6; k++) fm[k] = mat.getAsNumber(k).doubleValue();
                                            formCtm = ContentStreamWalker.matMult(fm, c);
                                        }
                                        double bx0 = 0, by0 = 0, bx1 = 1, by1 = 1;
                                        PdfArray fBBox = xStream.getAsArray(PdfName.BBox);
                                        if (fBBox != null && fBBox.size() == 4) {
                                            bx0 = fBBox.getAsNumber(0).doubleValue();
                                            by0 = fBBox.getAsNumber(1).doubleValue();
                                            bx1 = fBBox.getAsNumber(2).doubleValue();
                                            by1 = fBBox.getAsNumber(3).doubleValue();
                                        }
                                        double[] pxs = {
                                            formCtm[4]+formCtm[0]*bx0+formCtm[2]*by0,
                                            formCtm[4]+formCtm[0]*bx1+formCtm[2]*by0,
                                            formCtm[4]+formCtm[0]*bx0+formCtm[2]*by1,
                                            formCtm[4]+formCtm[0]*bx1+formCtm[2]*by1
                                        };
                                        double[] pys = {
                                            formCtm[5]+formCtm[1]*bx0+formCtm[3]*by0,
                                            formCtm[5]+formCtm[1]*bx1+formCtm[3]*by0,
                                            formCtm[5]+formCtm[1]*bx0+formCtm[3]*by1,
                                            formCtm[5]+formCtm[1]*bx1+formCtm[3]*by1
                                        };
                                        double fx0=pxs[0],fx1=pxs[0],fy0=pys[0],fy1=pys[0];
                                        for (int k=1;k<4;k++){
                                            if(pxs[k]<fx0)fx0=pxs[k]; if(pxs[k]>fx1)fx1=pxs[k];
                                            if(pys[k]<fy0)fy0=pys[k]; if(pys[k]>fy1)fy1=pys[k];
                                        }
                                        // If the form renders text, assign to its dominant text item
                                        try {
                                            PdfDictionary frd = xStream.getAsDictionary(PdfName.Resources);
                                            com.itextpdf.kernel.pdf.PdfResources fRes =
                                                frd != null ? new com.itextpdf.kernel.pdf.PdfResources(frd) : res;
                                            byte[] fb = xStream.getBytes();
                                            List<List<PdfObject>> fOps = ContentStreamWalker.parseOperators(fb, fRes);
                                            int textItem = findFormTextAssignment(fOps, items, formCtm, fRes, 0);
                                            if (textItem >= 0) {
                                                // Form XObject renders text — keep it in its
                                                // rightful P/H tag. Do NOT un-assign here.
                                                assignment[idx] = textItem;
                                                break;
                                            }
                                        } catch (Exception ignore2) {}
                                        // Form with no recognized text inside: could be a real
                                        // image, a decorative badge, or a form whose text-position
                                        // mapping failed. Prefer Figure/Formula if a candidate
                                        // covers the form's bbox; otherwise fall back to the
                                        // dominant item (do NOT un-assign, since un-assigning
                                        // untags legitimate content whose form-text detection
                                        // silently failed).
                                        int figIdx = findBestFigureItemByOverlap(items, fx0, fy0, fx1, fy1);
                                        if (figIdx >= 0) {
                                            assignment[idx] = figIdx;
                                        } else {
                                            assignment[idx] = findBestItemByOverlap(items, fx0, fy0, fx1, fy1);
                                        }
                                        break;
                                    }
                                }
                            }
                        } catch (Exception ignore) {}
                    }
                    // Bitmap image: photos are Figures — prefer a Figure/Formula plan item
                    // at the image's center. Only fall back to generic item search if none.
                    double cx = c[4] + 0.5 * c[0] + 0.5 * c[2];
                    double cy = c[5] + 0.5 * c[1] + 0.5 * c[3];
                    int figIdx = findBestFigureItemForPoint(items, cx, cy);
                    if (figIdx >= 0) {
                        assignment[idx] = figIdx;
                    } else {
                        assignment[idx] = findBestItemForPoint(items, cx, cy);
                        if (assignment[idx] < 0)
                            assignment[idx] = findNearestItemFallback(items, cx, cy, 80.0);
                        assignment[idx] = filterNonFigureDo(assignment[idx], items);
                    }
                    break;
                }
                default: break;
            }
        }
        return assignment;
    }

    /**
     * Serialize content stream, inserting BDC/EMC around runs of operators assigned
     * to each plan item.
     */
    static byte[] serializeWithAssignments(List<List<PdfObject>> ops, List<PlanItem> items,
                                            int[] assignment, int[][] mcids,
                                            boolean[] paragraphStart) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int currentItem = -1;  // index of currently-open BDC item, -1 = none
        int existingDepth = 0; // depth of BDC/BMC markers from the original stream
        int[] nextMcidIdx = new int[items.size()];  // per-item cursor into mcids[i]

        for (int idx = 0; idx < ops.size(); idx++) {
            List<PdfObject> op = ops.get(idx);
            String opName = ((com.itextpdf.kernel.pdf.PdfLiteral) op.get(op.size() - 1)).toString();
            boolean isAssignable = opName.equals("Tj") || opName.equals("TJ")
                                || opName.equals("'")  || opName.equals("\"")
                                || opName.equals("Do");

            if (isAssignable) {
                int newItem = assignment[idx];
                boolean hasMcid = (newItem >= 0) && mcids[newItem].length > 0;
                // Don't open our own BDC while inside an original BDC — nested marked-content
                // from two separate tagging passes confuses Acrobat into rendering errors.
                int effNew = (existingDepth == 0 && hasMcid) ? newItem : -1;
                // Force a new BDC block at a detected paragraph transition, even if
                // effNew == currentItem. This is what lets a single Gemini item that
                // covers multiple paragraphs become multiple <P> struct elements.
                boolean forceBreak = paragraphStart != null && paragraphStart[idx]
                                     && effNew >= 0 && effNew == currentItem;
                if (forceBreak) {
                    ContentStreamWalker.writeAscii(out, "EMC\n");
                    currentItem = -1;
                }

                if (effNew != currentItem) {
                    if (currentItem >= 0) ContentStreamWalker.writeAscii(out, "EMC\n");
                    currentItem = effNew;
                    if (effNew >= 0) {
                        PlanItem it = items.get(effNew);
                        // Take the next pre-allocated MCID for this plan item; if we exhausted
                        // them (shouldn't happen — simulation should have counted exactly), fall
                        // back to the last one so we don't crash. Either way, never duplicate.
                        int mIdx = Math.min(nextMcidIdx[effNew], mcids[effNew].length - 1);
                        nextMcidIdx[effNew]++;
                        int newMcid = mcids[effNew][mIdx];
                        String role = ContentStreamWalker.toRole(it.pdfTag);
                        boolean isHeading = it.pdfTag != null && it.pdfTag.matches("H[1-6]");
                        String bdc;
                        if (isHeading && it.text != null && !it.text.isBlank()) {
                            bdc = String.format(Locale.ROOT, "/%s <</MCID %d /ActualText %s>> BDC\n",
                                    role, newMcid, ContentStreamWalker.toUtf16BeHex(it.text));
                        } else {
                            bdc = String.format(Locale.ROOT, "/%s <</MCID %d>> BDC\n", role, newMcid);
                        }
                        ContentStreamWalker.writeAscii(out, bdc);
                    }
                }
            }
            // Close our open BDC before q, Q, or any original BDC/BMC marker.
            // Spanning these boundaries mismatches the marked-content and graphics-state
            // stacks, which Acrobat reports as "error processing this page".
            // Also close before ANY path-drawing op so decorative shapes/lines/borders
            // land outside our <P>/<H*> tags and get Artifact-wrapped by Stage 6.
            if ((opName.equals("q") || opName.equals("Q")
                    || opName.equals("BDC") || opName.equals("BMC")
                    || isPathOp(opName)) && currentItem >= 0) {
                ContentStreamWalker.writeAscii(out, "EMC\n");
                currentItem = -1;
            }
            ContentStreamWalker.writeOperator(out, op);
            // Track original BDC/BMC depth AFTER writing the operator
            if (opName.equals("BDC") || opName.equals("BMC")) {
                existingDepth++;
            } else if (opName.equals("EMC")) {
                if (existingDepth > 0) existingDepth--;
            }
            // Close BDC immediately after Do — prevents the block from crossing
            // XObject boundaries, which confuses Acrobat into hiding page text.
            if (opName.equals("Do") && currentItem >= 0) {
                ContentStreamWalker.writeAscii(out, "EMC\n");
                currentItem = -1;
            }
        }
        if (currentItem >= 0) ContentStreamWalker.writeAscii(out, "EMC\n");
        return out.toByteArray();
    }

    /**
     * Dry-run of {@link #serializeWithAssignments} that returns, for each plan item,
     * the count of distinct BDC blocks the serializer will open for it.
     *
     * This must mirror serializeWithAssignments's open/close conditions exactly,
     * otherwise we'll under- or over-allocate MCIDs.
     */
    static int[] countBdcBlocksPerItem(List<List<PdfObject>> ops, List<PlanItem> items,
            int[] assignment, boolean[] paragraphStart) {
        int[] counts = new int[items.size()];
        int currentItem = -1;
        int existingDepth = 0;
        for (int idx = 0; idx < ops.size(); idx++) {
            List<PdfObject> op = ops.get(idx);
            String opName = ((com.itextpdf.kernel.pdf.PdfLiteral) op.get(op.size() - 1)).toString();
            boolean isAssignable = opName.equals("Tj") || opName.equals("TJ")
                                || opName.equals("'")  || opName.equals("\"")
                                || opName.equals("Do");
            if (isAssignable) {
                int newItem = assignment[idx];
                boolean injectable = newItem >= 0
                    && !items.get(newItem).isExistingOnly
                    && !items.get(newItem).isArtifact
                    && !"Artifact".equals(items.get(newItem).pdfTag);
                int effNew = (existingDepth == 0 && injectable) ? newItem : -1;
                // Force block break at a paragraph transition — mirrors serializeWithAssignments.
                // Just reset currentItem; the next 'effNew != currentItem' branch will
                // increment the count naturally.
                boolean forceBreak = paragraphStart != null && paragraphStart[idx]
                                     && effNew >= 0 && effNew == currentItem;
                if (forceBreak) currentItem = -1;
                if (effNew != currentItem) {
                    if (effNew >= 0) counts[effNew]++;
                    currentItem = effNew;
                }
            }
            if ((opName.equals("q") || opName.equals("Q")
                    || opName.equals("BDC") || opName.equals("BMC")
                    || isPathOp(opName)) && currentItem >= 0) {
                currentItem = -1;
            }
            if (opName.equals("BDC") || opName.equals("BMC")) existingDepth++;
            else if (opName.equals("EMC") && existingDepth > 0) existingDepth--;
            if (opName.equals("Do") && currentItem >= 0) currentItem = -1;
        }
        return counts;
    }

    /**
     * If a Do (image/form xobject) got assigned to a non-Figure item, un-assign it —
     * decorative Do calls (borders, ornamental badges) drawn inside a text bbox
     * should be Artifact-wrapped by Stage 6, not folded into a body P tag.
     */
    private static int filterNonFigureDo(int itemIdx, List<PlanItem> items) {
        if (itemIdx < 0) return itemIdx;
        String t = items.get(itemIdx).pdfTag;
        if ("Figure".equals(t) || "Formula".equals(t)) return itemIdx;
        return -1;
    }

    /** Smallest-area Figure/Formula item whose bbox contains (x, y), or -1. */
    static int findBestFigureItemForPoint(List<PlanItem> items, double x, double y) {
        double padL = 40, padR = 18;
        int bestIdx = -1;
        double bestArea = Double.MAX_VALUE;
        for (int i = 0; i < items.size(); i++) {
            PlanItem it = items.get(i);
            if (it.isExistingOnly) continue;
            String t = it.pdfTag;
            if (!"Figure".equals(t) && !"Formula".equals(t)) continue;
            double[] b = it.bbox;
            double w = b[2] - b[0], h = b[3] - b[1];
            if (w < 1 || h < 1) continue;
            if (x >= b[0] - padL && x <= b[2] + padR && y >= b[1] && y <= b[3]) {
                double area = w * h;
                if (area < bestArea) { bestArea = area; bestIdx = i; }
            }
        }
        return bestIdx;
    }

    /** Figure/Formula item with greatest bbox-overlap fraction with (fx0..fy1), or -1. */
    static int findBestFigureItemByOverlap(List<PlanItem> items, double fx0, double fy0, double fx1, double fy1) {
        double fxArea = Math.max(1, (fx1 - fx0) * (fy1 - fy0));
        int bestIdx = -1;
        double bestOverlap = 0.05;
        for (int i = 0; i < items.size(); i++) {
            PlanItem it = items.get(i);
            if (it.isExistingOnly) continue;
            String t = it.pdfTag;
            if (!"Figure".equals(t) && !"Formula".equals(t)) continue;
            double[] b = it.bbox;
            if ((b[2] - b[0]) < 1 || (b[3] - b[1]) < 1) continue;
            double ox = Math.max(0, Math.min(fx1, b[2]) - Math.max(fx0, b[0]));
            double oy = Math.max(0, Math.min(fy1, b[3]) - Math.max(fy0, b[1]));
            double overlap = ox * oy / fxArea;
            if (overlap > bestOverlap) { bestOverlap = overlap; bestIdx = i; }
        }
        return bestIdx;
    }

    /** Path-drawing operators. Wrapping these inside a text struct element (P, H, etc.)
     *  is semantically wrong — they're decorative and should be Artifact. */
    private static boolean isPathOp(String op) {
        switch (op) {
            case "m": case "l": case "c": case "v": case "y": case "re": case "h":
            case "S": case "s": case "f": case "F": case "f*":
            case "B": case "B*": case "b": case "b*": case "n":
                return true;
            default:
                return false;
        }
    }

    /**
     * Detect ops that visually START a new paragraph inside their assigned plan item.
     * Signals: (1) large vertical gap between this op's baseline and the previous same-
     * item Tj (>= 1.4× the item's median line spacing, or >= 15pt absolute), or
     * (2) first-line indent (this op's x > the item's baseline-x + 3pt on a fresh line).
     *
     * The returned boolean[] is a flag per opIdx. Callers force a fresh BDC block at
     * these points so that a single Gemini item spanning multiple visual paragraphs
     * produces multiple MCIDs — which lets us group MCIDs into separate <P> struct
     * elements. This is the ONLY change to the content stream; MCID insertion at a
     * paragraph boundary is safe because it doesn't cross any q/Q/BDC/BMC.
     */
    static boolean[] detectParagraphStartOps(List<List<PdfObject>> ops, List<PlanItem> items,
                                              int[] assignment) {
        boolean[] out = new boolean[ops.size()];
        // Pass 1: gather per-item list of (opIdx, x, y).
        Map<Integer, List<double[]>> perItem = new HashMap<>();
        java.util.Deque<double[]> ctmStack = new java.util.ArrayDeque<>();
        ctmStack.push(new double[]{1,0,0,1,0,0});
        double[] tm = {1,0,0,1,0,0};
        double[] tlm = {1,0,0,1,0,0};
        double textLeading = 0;
        int existingDepth = 0;
        for (int idx = 0; idx < ops.size(); idx++) {
            List<PdfObject> op = ops.get(idx);
            String name = ((com.itextpdf.kernel.pdf.PdfLiteral) op.get(op.size() - 1)).toString();
            int n = op.size() - 1;
            switch (name) {
                case "BDC": case "BMC": existingDepth++; break;
                case "EMC": if (existingDepth > 0) existingDepth--; break;
                case "q": ctmStack.push(ctmStack.peek().clone()); break;
                case "Q": if (ctmStack.size() > 1) ctmStack.pop(); break;
                case "cm":
                    if (n == 6) {
                        double[] m = new double[6];
                        for (int k = 0; k < 6; k++) m[k] = ContentStreamWalker.asDouble(op.get(k));
                        ctmStack.push(ContentStreamWalker.matMult(m, ctmStack.pop()));
                    }
                    break;
                case "BT": tm = new double[]{1,0,0,1,0,0}; tlm = tm.clone(); break;
                case "Tm":
                    if (n == 6) {
                        for (int k = 0; k < 6; k++) tm[k] = ContentStreamWalker.asDouble(op.get(k));
                        tlm = tm.clone();
                    }
                    break;
                case "Td": case "TD":
                    if (n == 2) {
                        if ("TD".equals(name)) textLeading = -ContentStreamWalker.asDouble(op.get(1));
                        double[] tr = {1,0,0,1, ContentStreamWalker.asDouble(op.get(0)), ContentStreamWalker.asDouble(op.get(1))};
                        tlm = ContentStreamWalker.matMult(tr, tlm);
                        tm = tlm.clone();
                    }
                    break;
                case "TL":
                    if (n == 1) textLeading = ContentStreamWalker.asDouble(op.get(0));
                    break;
                case "T*": {
                    double[] tr = {1,0,0,1, 0, -textLeading};
                    tlm = ContentStreamWalker.matMult(tr, tlm);
                    tm = tlm.clone();
                    break;
                }
                case "'": case "\"": {
                    double[] tr = {1,0,0,1, 0, -textLeading};
                    tlm = ContentStreamWalker.matMult(tr, tlm);
                    tm = tlm.clone();
                    break;
                }
                default: break;
            }
            boolean isText = name.equals("Tj") || name.equals("TJ")
                          || name.equals("'")  || name.equals("\"");
            if (isText && existingDepth == 0) {
                int itemIdx = assignment[idx];
                if (itemIdx >= 0
                        && !items.get(itemIdx).isExistingOnly
                        && !items.get(itemIdx).isArtifact
                        && !"Artifact".equals(items.get(itemIdx).pdfTag)) {
                    double[] eff = ContentStreamWalker.matMult(tm, ctmStack.peek());
                    perItem.computeIfAbsent(itemIdx, k -> new ArrayList<>())
                        .add(new double[]{idx, eff[4], eff[5]});
                }
            }
        }

        // Pass 2: for each item, sort points by opIdx (already in that order), detect
        // paragraph boundaries as we walk. Compute median line spacing from the item's
        // own point y-gaps.
        for (List<double[]> pts : perItem.values()) {
            if (pts.size() < 2) continue;
            // Sort by opIdx (already inserted in idx order; guarantee).
            pts.sort((a, b) -> Double.compare(a[0], b[0]));

            // Compute median positive line-gap between consecutive DIFFERENT lines.
            List<Double> gaps = new ArrayList<>();
            double lastLineY = pts.get(0)[2];
            for (int i = 1; i < pts.size(); i++) {
                double y = pts.get(i)[2];
                double dy = lastLineY - y;
                if (dy > 3.0) { // new line (not same-line noise)
                    gaps.add(dy);
                    lastLineY = y;
                } else if (dy < -1.0) {
                    // op moved UP (unusual - maybe superscript). Ignore.
                } else {
                    // same line, keep lastLineY
                }
            }
            double medianGap;
            if (gaps.isEmpty()) continue;
            List<Double> sortedGaps = new ArrayList<>(gaps);
            Collections.sort(sortedGaps);
            medianGap = sortedGaps.get(sortedGaps.size() / 2);
            double gapThreshold = Math.max(medianGap * 1.4, 15.0);

            // Baseline x: min x across all points that begin a new line.
            double baseX = Double.MAX_VALUE;
            double lyForBase = pts.get(0)[2];
            for (double[] p : pts) {
                if (p[2] < lyForBase - 3.0 || p == pts.get(0)) {
                    if (p[1] < baseX) baseX = p[1];
                    lyForBase = p[2];
                }
            }
            double indentThreshold = baseX + 3.0;

            // Now mark paragraph starts.
            double prevY = pts.get(0)[2];
            for (int i = 1; i < pts.size(); i++) {
                double[] p = pts.get(i);
                double y = p[2];
                double gap = prevY - y;
                if (gap > 3.0) { // new line vs previous op
                    boolean bigGap = gap > gapThreshold;
                    boolean indented = p[1] > indentThreshold;
                    if (bigGap || indented) {
                        out[(int) p[0]] = true;
                    }
                    prevY = y;
                }
            }
        }
        return out;
    }

    /**
     * Walk ops mirroring countBdcBlocksPerItem's block boundaries, but capture per-block
     * (y, minX, fontSize) of the text-showing ops inside it. Returned in block order
     * (matching mcids[i][blockIdx]). Do-only blocks (image xobjects with no text) get
     * a NaN entry so the block count still matches.
     */
    static Map<Integer, List<double[]>> computeBlockPositions(
            List<List<PdfObject>> ops, List<PlanItem> items, int[] assignment,
            boolean[] paragraphStart) {
        Map<Integer, List<double[]>> result = new HashMap<>();
        java.util.Deque<double[]> ctmStack = new java.util.ArrayDeque<>();
        ctmStack.push(new double[]{1,0,0,1,0,0});
        double[] tm = {1,0,0,1,0,0};
        double[] tlm = {1,0,0,1,0,0};
        double textLeading = 0;
        double currentFontSize = Double.NaN;
        int currentItem = -1;
        int existingDepth = 0;
        double blockY = Double.NaN;
        double blockMinX = Double.NaN;
        double blockFontSize = Double.NaN;
        double blockIsParaStart = 0.0;

        for (int idx = 0; idx < ops.size(); idx++) {
            List<PdfObject> op = ops.get(idx);
            String opName = ((com.itextpdf.kernel.pdf.PdfLiteral) op.get(op.size() - 1)).toString();
            int n = op.size() - 1;

            switch (opName) {
                case "q": ctmStack.push(ctmStack.peek().clone()); break;
                case "Q": if (ctmStack.size() > 1) ctmStack.pop(); break;
                case "cm":
                    if (n == 6) {
                        double[] m = new double[6];
                        for (int k = 0; k < 6; k++) m[k] = ContentStreamWalker.asDouble(op.get(k));
                        ctmStack.push(ContentStreamWalker.matMult(m, ctmStack.pop()));
                    }
                    break;
                case "BT":
                    tm = new double[]{1,0,0,1,0,0};
                    tlm = tm.clone();
                    break;
                case "Tm":
                    if (n == 6) {
                        for (int k = 0; k < 6; k++) tm[k] = ContentStreamWalker.asDouble(op.get(k));
                        tlm = tm.clone();
                    }
                    break;
                case "Td": case "TD":
                    if (n == 2) {
                        if ("TD".equals(opName)) textLeading = -ContentStreamWalker.asDouble(op.get(1));
                        double[] tr = {1,0,0,1, ContentStreamWalker.asDouble(op.get(0)), ContentStreamWalker.asDouble(op.get(1))};
                        tlm = ContentStreamWalker.matMult(tr, tlm);
                        tm = tlm.clone();
                    }
                    break;
                case "TL":
                    if (n == 1) textLeading = ContentStreamWalker.asDouble(op.get(0));
                    break;
                case "T*": {
                    double[] tr = {1,0,0,1, 0, -textLeading};
                    tlm = ContentStreamWalker.matMult(tr, tlm);
                    tm = tlm.clone();
                    break;
                }
                case "'": case "\"": {
                    double[] tr = {1,0,0,1, 0, -textLeading};
                    tlm = ContentStreamWalker.matMult(tr, tlm);
                    tm = tlm.clone();
                    break;
                }
                case "Tf":
                    if (n >= 2) currentFontSize = ContentStreamWalker.asDouble(op.get(1));
                    break;
                default: break;
            }

            boolean isAssignable = opName.equals("Tj") || opName.equals("TJ")
                                || opName.equals("'")  || opName.equals("\"")
                                || opName.equals("Do");
            if (isAssignable) {
                int newItem = assignment[idx];
                boolean injectable = newItem >= 0
                    && !items.get(newItem).isExistingOnly
                    && !items.get(newItem).isArtifact
                    && !"Artifact".equals(items.get(newItem).pdfTag);
                int effNew = (existingDepth == 0 && injectable) ? newItem : -1;
                boolean pStart = paragraphStart != null && paragraphStart[idx];
                boolean forceBreak = pStart && effNew >= 0 && effNew == currentItem;
                if (forceBreak) {
                    result.computeIfAbsent(currentItem, k -> new ArrayList<>())
                        .add(new double[]{blockY, blockMinX, blockFontSize, blockIsParaStart});
                    currentItem = -1;
                    blockY = Double.NaN;
                    blockMinX = Double.NaN;
                    blockFontSize = Double.NaN;
                    blockIsParaStart = 0.0;
                }
                if (effNew != currentItem) {
                    if (currentItem >= 0) {
                        result.computeIfAbsent(currentItem, k -> new ArrayList<>())
                            .add(new double[]{blockY, blockMinX, blockFontSize, blockIsParaStart});
                    }
                    currentItem = effNew;
                    blockY = Double.NaN;
                    blockMinX = Double.NaN;
                    blockFontSize = Double.NaN;
                    // Mark the NEW block as paragraph-start if the op that just opened it was
                    // flagged (either via forceBreak just above, or a natural pStart on entry).
                    blockIsParaStart = (pStart && effNew >= 0) ? 1.0 : 0.0;
                }
                if (currentItem >= 0 && !opName.equals("Do")) {
                    double[] eff = ContentStreamWalker.matMult(tm, ctmStack.peek());
                    double x = eff[4], y = eff[5];
                    if (Double.isNaN(blockY) || y < blockY) blockY = y;
                    if (Double.isNaN(blockMinX) || x < blockMinX) blockMinX = x;
                    if (Double.isNaN(blockFontSize) && !Double.isNaN(currentFontSize)) {
                        blockFontSize = currentFontSize;
                    }
                }
            }
            if ((opName.equals("q") || opName.equals("Q")
                    || opName.equals("BDC") || opName.equals("BMC")
                    || isPathOp(opName)) && currentItem >= 0) {
                result.computeIfAbsent(currentItem, k -> new ArrayList<>())
                    .add(new double[]{blockY, blockMinX, blockFontSize, blockIsParaStart});
                currentItem = -1;
                blockY = Double.NaN;
                blockMinX = Double.NaN;
                blockFontSize = Double.NaN;
                blockIsParaStart = 0.0;
            }
            if (opName.equals("BDC") || opName.equals("BMC")) existingDepth++;
            else if (opName.equals("EMC") && existingDepth > 0) existingDepth--;
            if (opName.equals("Do") && currentItem >= 0) {
                result.computeIfAbsent(currentItem, k -> new ArrayList<>())
                    .add(new double[]{blockY, blockMinX, blockFontSize, blockIsParaStart});
                currentItem = -1;
                blockY = Double.NaN;
                blockMinX = Double.NaN;
                blockFontSize = Double.NaN;
                blockIsParaStart = 0.0;
            }
        }
        if (currentItem >= 0) {
            result.computeIfAbsent(currentItem, k -> new ArrayList<>())
                .add(new double[]{blockY, blockMinX, blockFontSize, blockIsParaStart});
        }
        return result;
    }

    /**
     * Allocate MCIDs for one item, splitting a large P into multiple sibling <P>s at
     * paragraph boundaries detected in blockPositions. For non-P items or when we
     * can't confidently detect breaks, falls back to one tag holding all MCIDs.
     *
     * Struct-tree only — content stream is not touched, so this can't corrupt the
     * PDF's rendering (unlike the earlier pre-assignment plan-item split attempt).
     */
    static void allocateMcidsSplittingParagraphs(TagTreePointer tp, PlanItem it, int need,
            int[] mcidsOut, List<double[]> blockPositions, boolean continueTag) {
        String role = ContentStreamWalker.toRole(it.pdfTag);

        // Only attempt paragraph split for P items with at least 2 blocks and a
        // block-position array whose length matches. blockPositions[m][3] == 1.0
        // means the m-th block was opened by an op flagged as a paragraph start
        // (see detectParagraphStartOps).
        boolean canSplit = "P".equals(it.pdfTag)
                        && need >= 2
                        && blockPositions != null
                        && blockPositions.size() == need;
        if (!canSplit) {
            // continueTag means this item's content flows into the previous item's
            // still-open <P> struct element (cross-item paragraph continuation).
            // In that case skip the outer addTag/moveToParent so MCIDs land under
            // the parent's currently-open tag.
            if (!continueTag) tp.addTag(role);
            for (int m = 0; m < need; m++) mcidsOut[m] = ContentStreamWalker.obtainMcid(tp);
            if (!continueTag) tp.moveToParent();
            return;
        }

        // Walk blocks. Open a fresh <P> whenever a block is marked as a paragraph
        // start (from detectParagraphStartOps). Block 0 always shares the initial tag.
        if (!continueTag) tp.addTag(role);
        for (int m = 0; m < need; m++) {
            double[] bp = blockPositions.get(m);
            boolean isParagraphStart = m > 0 && bp.length >= 4 && bp[3] >= 0.5;
            if (isParagraphStart) {
                tp.moveToParent();
                tp.addTag(role);
            }
            mcidsOut[m] = ContentStreamWalker.obtainMcid(tp);
        }
        if (!continueTag) tp.moveToParent();
    }

    /** Return index of the smallest-area item whose padded bbox contains (x, y), or -1. */
    static int findBestItemForPoint(List<PlanItem> items, double x, double y) {
        // Pass 1: strict vertical containment (no vertical padding). A point that
        // truly falls inside one item's own bbox must win that item outright —
        // otherwise a smaller-area neighbor's vertical padding can "reach into"
        // this item's territory and steal the point via the area tiebreak below.
        // This matters most for tightly-packed single-line items (e.g. TOC/list
        // entries only ~3pt apart, closer than the padV=8 rescue margin), where
        // it caused two adjacent lines to collapse into one tag.
        int strict = findBestItemForPointInternal(items, x, y, /*useVerticalPad=*/false);
        if (strict >= 0) return strict;
        // Pass 2: fall back to vertical padding to rescue operators whose point
        // sits just outside a loosely-estimated Gemini bbox edge.
        return findBestItemForPointInternal(items, x, y, /*useVerticalPad=*/true);
    }

    private static int findBestItemForPointInternal(List<PlanItem> items, double x, double y, boolean useVerticalPad) {
        double padL = 40, padR = 18, padV = 8;
        int bestIdx = -1;
        double bestArea = Double.MAX_VALUE;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).isExistingOnly) continue;
            double[] b = items.get(i).bbox;
            double w = b[2] - b[0], h = b[3] - b[1];
            if (w < 1 || h < 1) continue;
            String itag = items.get(i).pdfTag;
            // Headings: no bottom padding so the next paragraph's first line doesn't
            // get pulled into the heading box (heading bbox is short, smaller-area
            // tiebreaker would otherwise win against the larger paragraph below).
            boolean isHeading = itag != null && itag.matches("H[1-6]");
            double padTop = useVerticalPad ? padV : 0.0;
            double padBot = (useVerticalPad && !isHeading) ? padV : 0.0;
            if (x >= b[0] - padL && x <= b[2] + padR && y >= b[1] - padBot && y <= b[3] + padTop) {
                double area = w * h;
                if (area < bestArea) { bestArea = area; bestIdx = i; }
            }
        }
        return bestIdx;
    }

    /** Return index of the item with greatest bbox-overlap fraction with (fx0,fy0,fx1,fy1), or -1. */
    static int findBestItemByOverlap(List<PlanItem> items, double fx0, double fy0, double fx1, double fy1) {
        double fxArea = Math.max(1, (fx1 - fx0) * (fy1 - fy0));
        int bestIdx = -1;
        double bestOverlap = 0.05;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).isExistingOnly) continue;
            double[] b = items.get(i).bbox;
            if ((b[2] - b[0]) < 1 || (b[3] - b[1]) < 1) continue;
            double ox = Math.max(0, Math.min(fx1, b[2]) - Math.max(fx0, b[0]));
            double oy = Math.max(0, Math.min(fy1, b[3]) - Math.max(fy0, b[1]));
            double overlap = ox * oy / fxArea;
            if (overlap > bestOverlap) { bestOverlap = overlap; bestIdx = i; }
        }
        return bestIdx;
    }

    /**
     * Fallback: return the non-existing item whose bbox is closest to (x,y), provided
     * the distance from (x,y) to the nearest edge of the bbox is within maxDist points.
     * Returns -1 if no item is within maxDist.
     */
    static int findNearestItemFallback(List<PlanItem> items, double x, double y, double maxDist) {
        int bestIdx = -1;
        double bestDist = maxDist;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).isExistingOnly) continue;
            double[] b = items.get(i).bbox;
            if ((b[2] - b[0]) < 1 || (b[3] - b[1]) < 1) continue;
            double dx = Math.max(0, Math.max(b[0] - x, x - b[2]));
            double dy = Math.max(0, Math.max(b[1] - y, y - b[3]));
            double dist = Math.sqrt(dx * dx + dy * dy);
            if (dist < bestDist) { bestDist = dist; bestIdx = i; }
        }
        return bestIdx;
    }

    /**
     * Walk a Form XObject's operator list and return the plan-item index that the
     * plurality of text operators inside the form map to, or -1 if the form contains no text.
     */
    static int findFormTextAssignment(List<List<PdfObject>> formOps, List<PlanItem> items,
                                      double[] parentCtm,
                                      com.itextpdf.kernel.pdf.PdfResources res, int depth) {
        if (depth > 4) return -1;
        java.util.Deque<double[]> ctmStack = new java.util.ArrayDeque<>();
        ctmStack.push(parentCtm.clone());
        double[] tm  = {1,0,0,1,0,0};
        double[] tlm = {1,0,0,1,0,0};
        java.util.Map<Integer, Integer> counts = new java.util.HashMap<>();

        for (List<PdfObject> op : formOps) {
            String name = ((com.itextpdf.kernel.pdf.PdfLiteral) op.get(op.size()-1)).toString();
            int n = op.size() - 1;
            switch (name) {
                case "q": ctmStack.push(ctmStack.peek().clone()); break;
                case "Q": if (ctmStack.size() > 1) ctmStack.pop(); break;
                case "cm":
                    if (n == 6) {
                        double[] m = new double[6];
                        for (int k = 0; k < 6; k++) m[k] = ContentStreamWalker.asDouble(op.get(k));
                        ctmStack.push(ContentStreamWalker.matMult(m, ctmStack.pop()));
                    }
                    break;
                case "BT": tm = new double[]{1,0,0,1,0,0}; tlm = tm.clone(); break;
                case "Tm":
                    if (n == 6) {
                        for (int k = 0; k < 6; k++) tm[k] = ContentStreamWalker.asDouble(op.get(k));
                        tlm = tm.clone();
                    }
                    break;
                case "Td": case "TD":
                    if (n == 2) {
                        double[] tr = {1,0,0,1, ContentStreamWalker.asDouble(op.get(0)), ContentStreamWalker.asDouble(op.get(1))};
                        tlm = ContentStreamWalker.matMult(tr, tlm);
                        tm  = tlm.clone();
                    }
                    break;
                case "Tj": case "TJ": case "'": case "\"": {
                    double[] eff = ContentStreamWalker.matMult(tm, ctmStack.peek());
                    int best = findBestItemForPoint(items, eff[4], eff[5]);
                    if (best >= 0) counts.merge(best, 1, Integer::sum);
                    break;
                }
                case "Do": {
                    double[] c = ctmStack.peek();
                    if (n >= 1 && op.get(0) instanceof PdfName) {
                        try {
                            PdfDictionary xobjs = res.getResource(PdfName.XObject);
                            if (xobjs != null) {
                                PdfObject xref = xobjs.get((PdfName) op.get(0));
                                if (xref instanceof PdfIndirectReference)
                                    xref = ((PdfIndirectReference) xref).getRefersTo(true);
                                if (xref instanceof PdfStream) {
                                    PdfStream xs = (PdfStream) xref;
                                    if (PdfName.Form.equals(xs.getAsName(PdfName.Subtype))) {
                                        double[] nestedCtm = c.clone();
                                        PdfArray mat = xs.getAsArray(PdfName.Matrix);
                                        if (mat != null && mat.size() == 6) {
                                            double[] fm = new double[6];
                                            for (int k = 0; k < 6; k++) fm[k] = mat.getAsNumber(k).doubleValue();
                                            nestedCtm = ContentStreamWalker.matMult(fm, c);
                                        }
                                        PdfDictionary frd = xs.getAsDictionary(PdfName.Resources);
                                        com.itextpdf.kernel.pdf.PdfResources fRes =
                                            frd != null ? new com.itextpdf.kernel.pdf.PdfResources(frd) : res;
                                        byte[] fb = xs.getBytes();
                                        List<List<PdfObject>> nested = ContentStreamWalker.parseOperators(fb, fRes);
                                        int sub = findFormTextAssignment(nested, items, nestedCtm, fRes, depth + 1);
                                        if (sub >= 0) counts.merge(sub, 1, Integer::sum);
                                    }
                                }
                            }
                        } catch (Exception ignore) {}
                    }
                    break;
                }
                default: break;
            }
        }

        if (counts.isEmpty()) return -1;
        return counts.entrySet().stream()
                .max(java.util.Map.Entry.comparingByValue())
                .get().getKey();
    }

    /**
     * Sort struct tree elements by Gemini reading order for partially-tagged pages.
     * Uses the already-in-memory byPage plan (no JSON re-read needed).
     */
    static void sortStructByPlanOrder(PdfDocument doc, Map<Integer, List<PlanItem>> byPage) {
        try {
            if (doc.getStructTreeRoot() == null) return;

            Set<Integer> partialPages = new HashSet<>();
            for (Map.Entry<Integer, List<PlanItem>> e : byPage.entrySet()) {
                for (PlanItem it : e.getValue()) {
                    if (it.isExistingOnly) { partialPages.add(e.getKey()); break; }
                }
            }
            if (partialPages.isEmpty()) return;

            PdfDictionary root = doc.getStructTreeRoot().getPdfObject();
            PdfDictionary container = root;
            PdfArray rootKids = root.getAsArray(PdfName.K);
            if (rootKids != null && rootKids.size() == 1) {
                PdfObject only = rootKids.get(0);
                if (only instanceof PdfIndirectReference)
                    only = ((PdfIndirectReference) only).getRefersTo(true);
                if (only instanceof PdfDictionary) {
                    PdfName s = ((PdfDictionary) only).getAsName(PdfName.S);
                    if (s != null && ("Document".equals(s.getValue()) || "Part".equals(s.getValue())))
                        container = (PdfDictionary) only;
                }
            }

            PdfArray kidsArray = container.getAsArray(PdfName.K);
            if (kidsArray == null || kidsArray.size() <= 1) return;

            for (int pageNum : partialPages) {
                List<PlanItem> planItems = byPage.get(pageNum);
                if (planItems == null) continue;

                Map<Integer, double[]> mcidBboxMap;
                try {
                    mcidBboxMap = (pageNum >= 1 && pageNum <= doc.getNumberOfPages())
                        ? Stage4AltText.buildMcidBboxMap(doc.getPage(pageNum))
                        : Collections.emptyMap();
                } catch (Exception e2) { mcidBboxMap = Collections.emptyMap(); }

                List<Integer> pageKidIndices = new ArrayList<>();
                for (int i = 0; i < kidsArray.size(); i++) {
                    int pg = firstPageOfStructElem(kidsArray.get(i), doc);
                    if (pg == pageNum) pageKidIndices.add(i);
                }
                if (pageKidIndices.size() <= 1) continue;

                final Map<Integer, double[]> finalMcidBboxMap = mcidBboxMap;
                final List<PlanItem> finalPlanItems = planItems;
                final PdfArray snapshot = kidsArray;
                pageKidIndices.sort((ia, ib) -> {
                    double[] ba = getPlanElemBbox(snapshot.get(ia), finalMcidBboxMap, doc);
                    double[] bb = getPlanElemBbox(snapshot.get(ib), finalMcidBboxMap, doc);
                    return Integer.compare(
                        getPlanReadingOrder(ba, finalPlanItems),
                        getPlanReadingOrder(bb, finalPlanItems));
                });

                List<PdfObject> allKids = new ArrayList<>();
                for (int i = 0; i < kidsArray.size(); i++) allKids.add(kidsArray.get(i));

                List<PdfObject> sortedPageKids = new ArrayList<>();
                for (int idx : pageKidIndices) sortedPageKids.add(allKids.get(idx));

                Set<Integer> pageKidSet = new HashSet<>(pageKidIndices);
                List<PdfObject> rebuilt = new ArrayList<>();
                int sortedPos = 0;
                for (int i = 0; i < allKids.size(); i++) {
                    if (pageKidSet.contains(i)) rebuilt.add(sortedPageKids.get(sortedPos++));
                    else rebuilt.add(allKids.get(i));
                }
                PdfArray newKids = new PdfArray();
                for (PdfObject obj : rebuilt) newKids.add(obj);
                container.put(PdfName.K, newKids);
                kidsArray = newKids;
                System.out.printf("  Sorted %d struct elements by reading order on page %d%n",
                    pageKidIndices.size(), pageNum);
            }
        } catch (Exception e) {
            System.err.println("  [warn] sortStructByPlanOrder: " + e.getMessage());
        }
    }

    private static double[] getPlanElemBbox(PdfObject obj, Map<Integer, double[]> mcidBboxMap,
            PdfDocument doc) {
        if (obj instanceof PdfIndirectReference)
            obj = ((PdfIndirectReference) obj).getRefersTo(true);
        if (!(obj instanceof PdfDictionary)) return null;
        List<Integer> mcids = new ArrayList<>();
        Stage4AltText.collectMcidsInSubtree((PdfDictionary) obj, mcids);
        if (mcids.isEmpty()) return null;
        double x0 = Double.POSITIVE_INFINITY, y0 = Double.POSITIVE_INFINITY;
        double x1 = Double.NEGATIVE_INFINITY, y1 = Double.NEGATIVE_INFINITY;
        for (int m : mcids) {
            double[] b = mcidBboxMap.get(m);
            if (b == null) continue;
            x0 = Math.min(x0, b[0]); y0 = Math.min(y0, b[1]);
            x1 = Math.max(x1, b[2]); y1 = Math.max(y1, b[3]);
        }
        return (x0 < x1) ? new double[]{x0, y0, x1, y1} : null;
    }

    private static int getPlanReadingOrder(double[] bbox, List<PlanItem> planItems) {
        if (bbox == null || planItems == null || planItems.isEmpty()) return Integer.MAX_VALUE;
        double area = Math.max(1, (bbox[2] - bbox[0]) * (bbox[3] - bbox[1]));
        int bestOrder = Integer.MAX_VALUE;
        double bestOverlap = 0.0;
        for (PlanItem it : planItems) {
            if (it.bbox == null) continue;
            double[] b = it.bbox;
            double ox = Math.max(0, Math.min(bbox[2], b[2]) - Math.max(bbox[0], b[0]));
            double oy = Math.max(0, Math.min(bbox[3], b[3]) - Math.max(bbox[1], b[1]));
            double overlap = ox * oy / area;
            if (overlap > bestOverlap) {
                bestOverlap = overlap;
                bestOrder = it.readingOrder == null ? Integer.MAX_VALUE : it.readingOrder;
            }
        }
        return bestOrder;
    }
}
