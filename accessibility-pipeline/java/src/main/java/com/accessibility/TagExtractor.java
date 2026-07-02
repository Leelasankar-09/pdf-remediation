package com.accessibility;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.itextpdf.kernel.geom.Rectangle;
import com.itextpdf.kernel.pdf.*;
import com.itextpdf.kernel.pdf.canvas.parser.EventType;
import com.itextpdf.kernel.pdf.canvas.parser.PdfCanvasProcessor;
import com.itextpdf.kernel.pdf.canvas.parser.data.IEventData;
import com.itextpdf.kernel.pdf.canvas.parser.data.ImageRenderInfo;
import com.itextpdf.kernel.pdf.canvas.parser.data.TextRenderInfo;
import com.itextpdf.kernel.pdf.canvas.parser.listener.IEventListener;
import com.itextpdf.kernel.pdf.tagging.*;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.*;

/**
 * TagExtractor — walks the struct tree of a tagged PDF, maps each struct element
 * to its MCID(s), computes bboxes via PdfCanvasProcessor, and writes
 * /tmp/newsletter_tags.json.
 *
 * Run:
 *   cd .../accessibility-pipeline/java
 *   mvn compile exec:java -Dexec.mainClass=com.accessibility.TagExtractor
 */
public class TagExtractor {

    // ─── Entry point ────────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        String pdfPath = "/Users/srimaan.sathvikkonda/PDF_Remediation/accessibility-pipeline/samples/newsletter-maryland.pdf";
        String outPath = "/tmp/newsletter_tags.json";

        System.out.println("Opening: " + pdfPath);
        PdfDocument pdf = new PdfDocument(new PdfReader(pdfPath));

        int pageCount = pdf.getNumberOfPages();
        System.out.println("Pages: " + pageCount);

        // ── 1. Build per-page MCID→bbox maps via PdfCanvasProcessor ─────────────
        // mcidBboxes.get(pageNum).get(mcid) = accumulated bbox
        Map<Integer, Map<Integer, float[]>> mcidBboxes = new HashMap<>();
        // mcidText.get(pageNum).get(mcid) = collected text
        Map<Integer, Map<Integer, StringBuilder>> mcidText = new HashMap<>();

        for (int p = 1; p <= pageCount; p++) {
            Map<Integer, float[]>         bboxMap = new HashMap<>();
            Map<Integer, StringBuilder>   textMap = new HashMap<>();
            mcidBboxes.put(p, bboxMap);
            mcidText.put(p, textMap);

            PdfPage page = pdf.getPage(p);
            McidCollector listener = new McidCollector(bboxMap, textMap);
            PdfCanvasProcessor processor = new PdfCanvasProcessor(listener);
            try {
                processor.processPageContent(page);
            } catch (Exception e) {
                System.err.println("  Warning: page " + p + " processor error: " + e.getMessage());
            }
        }

        // ── 2. Walk the struct tree ──────────────────────────────────────────────
        List<Map<String, Object>> entries = new ArrayList<>();
        PdfStructTreeRoot root = pdf.getStructTreeRoot();
        if (root == null) {
            System.err.println("PDF is not tagged — no struct tree root.");
            pdf.close();
            return;
        }

        // Build page-number lookup: PdfIndirectReference of page dict → 1-based page num
        Map<Integer, Integer> pageRefToNum = new HashMap<>();
        for (int p = 1; p <= pageCount; p++) {
            PdfPage pg = pdf.getPage(p);
            if (pg != null) {
                pageRefToNum.put(pg.getPdfObject().getIndirectReference().getObjNumber(), p);
            }
        }

        // Recurse through struct tree
        for (IStructureNode child : root.getKids()) {
            walkStruct(child, mcidBboxes, mcidText, pageRefToNum, entries, pageCount);
        }

        pdf.close();

        // ── 3. Sort by page then y0 descending (reading order top→bottom) ────────
        entries.sort((a, b) -> {
            int pa = (int) a.get("page");
            int pb = (int) b.get("page");
            if (pa != pb) return Integer.compare(pa, pb);
            double ya = (double) a.get("y0");
            double yb = (double) b.get("y0");
            return Double.compare(yb, ya); // higher y0 first (top of page)
        });

        // ── 4. Write JSON ────────────────────────────────────────────────────────
        ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        mapper.writeValue(Paths.get(outPath).toFile(), entries);
        System.out.println("Written " + entries.size() + " entries → " + outPath);

        // ── 5. Print summary for first 3 pages ───────────────────────────────────
        System.out.println("\n=== First 3 pages tag summary ===");
        int printed = 0;
        for (Map<String, Object> e : entries) {
            if ((int) e.get("page") > 3) break;
            System.out.printf("  p%-2d  %-10s  bbox=[%6.1f,%6.1f,%6.1f,%6.1f]  \"%s\"%n",
                e.get("page"),
                e.get("tag"),
                e.get("x0"), e.get("y0"), e.get("x1"), e.get("y1"),
                e.get("text"));
            printed++;
        }
        System.out.println("Total entries on pages 1-3: " + printed);
    }

    // ─── Recursive struct tree walker ───────────────────────────────────────────

    private static void walkStruct(
            IStructureNode node,
            Map<Integer, Map<Integer, float[]>> mcidBboxes,
            Map<Integer, Map<Integer, StringBuilder>> mcidText,
            Map<Integer, Integer> pageRefToNum,
            List<Map<String, Object>> entries,
            int pageCount) {

        if (!(node instanceof PdfStructElem)) return;
        PdfStructElem elem = (PdfStructElem) node;

        String role = getRoleName(elem);

        // Collect all MCIDs referenced by this element (possibly across pages)
        // An element may have:
        //   K = <number>           → single MCID on the element's own page
        //   K = [{MCID: n, Pg: ref}, ...]  → MCRs with explicit page refs
        //   K = [child elems ...]  → children (recurse)
        List<McidRef> mcidRefs = collectMcidRefs(elem, pageRefToNum);

        if (!mcidRefs.isEmpty()) {
            // Accumulate bbox and text across all MCIDs
            float x0 = Float.MAX_VALUE, y0 = Float.MAX_VALUE;
            float x1 = -Float.MAX_VALUE, y1 = -Float.MAX_VALUE;
            StringBuilder sb = new StringBuilder();
            int pageNum = -1;

            for (McidRef ref : mcidRefs) {
                if (pageNum < 0) pageNum = ref.page;
                Map<Integer, float[]> bboxMap = mcidBboxes.getOrDefault(ref.page, Collections.emptyMap());
                Map<Integer, StringBuilder> textMap = mcidText.getOrDefault(ref.page, Collections.emptyMap());

                float[] bbox = bboxMap.get(ref.mcid);
                if (bbox != null) {
                    x0 = Math.min(x0, bbox[0]);
                    y0 = Math.min(y0, bbox[1]);
                    x1 = Math.max(x1, bbox[2]);
                    y1 = Math.max(y1, bbox[3]);
                }
                StringBuilder t = textMap.get(ref.mcid);
                if (t != null && t.length() > 0) {
                    if (sb.length() > 0) sb.append(" ");
                    sb.append(t);
                }
            }

            // Only emit if we got at least a page number
            if (pageNum > 0) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("page", pageNum);
                entry.put("tag", role);
                String text = sb.toString().trim().replaceAll("\\s+", " ");
                entry.put("text", text.length() > 60 ? text.substring(0, 60) : text);

                if (x0 != Float.MAX_VALUE) {
                    entry.put("x0", round2(x0));
                    entry.put("y0", round2(y0));
                    entry.put("x1", round2(x1));
                    entry.put("y1", round2(y1));
                } else {
                    entry.put("x0", 0.0);
                    entry.put("y0", 0.0);
                    entry.put("x1", 0.0);
                    entry.put("y1", 0.0);
                }
                entries.add(entry);
            }
        }

        // Always recurse into children
        List<IStructureNode> kids = elem.getKids();
        if (kids != null) {
            for (IStructureNode kid : kids) {
                walkStruct(kid, mcidBboxes, mcidText, pageRefToNum, entries, pageCount);
            }
        }
    }

    // ─── MCID reference extraction ───────────────────────────────────────────────

    static class McidRef {
        int page;
        int mcid;
        McidRef(int page, int mcid) { this.page = page; this.mcid = mcid; }
    }

    private static List<McidRef> collectMcidRefs(PdfStructElem elem, Map<Integer, Integer> pageRefToNum) {
        List<McidRef> refs = new ArrayList<>();
        PdfDictionary d = elem.getPdfObject();

        // Determine the element's own page (if present at elem level)
        int elemPage = resolvePageRef(d.get(PdfName.Pg), pageRefToNum);

        PdfObject k = d.get(PdfName.K);
        if (k == null) return refs;

        collectFromKObject(k, elemPage, pageRefToNum, refs);
        return refs;
    }

    private static void collectFromKObject(PdfObject k, int parentPage,
                                           Map<Integer, Integer> pageRefToNum,
                                           List<McidRef> refs) {
        if (k == null) return;

        if (k.getType() == PdfObject.NUMBER) {
            // Direct MCID integer
            int mcid = ((PdfNumber) k).intValue();
            if (parentPage > 0) refs.add(new McidRef(parentPage, mcid));

        } else if (k.getType() == PdfObject.DICTIONARY) {
            PdfDictionary kd = (PdfDictionary) k;
            PdfName type = kd.getAsName(PdfName.Type);

            if (PdfName.MCR.equals(type)) {
                // Marked Content Reference dict
                PdfNumber mcidNum = kd.getAsNumber(PdfName.MCID);
                if (mcidNum != null) {
                    int pageNum = resolvePageRef(kd.get(PdfName.Pg), pageRefToNum);
                    if (pageNum < 0) pageNum = parentPage;
                    if (pageNum > 0) refs.add(new McidRef(pageNum, mcidNum.intValue()));
                }
            } else if (PdfName.OBJR.equals(type)) {
                // Object Reference — skip (e.g. annotations), not an MCID
            } else {
                // Could be an inline struct elem dict — check for MCID key directly
                PdfNumber mcidNum = kd.getAsNumber(PdfName.MCID);
                if (mcidNum != null) {
                    int pageNum = resolvePageRef(kd.get(PdfName.Pg), pageRefToNum);
                    if (pageNum < 0) pageNum = parentPage;
                    if (pageNum > 0) refs.add(new McidRef(pageNum, mcidNum.intValue()));
                }
            }

        } else if (k.getType() == PdfObject.ARRAY) {
            PdfArray arr = (PdfArray) k;
            for (int i = 0; i < arr.size(); i++) {
                collectFromKObject(arr.get(i), parentPage, pageRefToNum, refs);
            }
        }
    }

    private static int resolvePageRef(PdfObject pgObj, Map<Integer, Integer> pageRefToNum) {
        if (pgObj == null) return -1;
        PdfObject resolved = pgObj;
        if (resolved instanceof PdfIndirectReference) {
            resolved = ((PdfIndirectReference) resolved).getRefersTo();
        }
        if (resolved instanceof PdfDictionary) {
            PdfIndirectReference ref = resolved.getIndirectReference();
            if (ref != null) {
                return pageRefToNum.getOrDefault(ref.getObjNumber(), -1);
            }
        }
        return -1;
    }

    // ─── Role name extraction ────────────────────────────────────────────────────

    private static String getRoleName(PdfStructElem elem) {
        PdfDictionary d = elem.getPdfObject();
        // Try S (structure type) first
        PdfName s = d.getAsName(PdfName.S);
        if (s != null) return s.getValue();
        return "Unknown";
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────────

    private static double round2(float v) {
        return Math.round(v * 100.0) / 100.0;
    }

    // ─── PdfCanvasProcessor listener ─────────────────────────────────────────────

    static class McidCollector implements IEventListener {

        private final Map<Integer, float[]>       bboxMap;
        private final Map<Integer, StringBuilder> textMap;

        // iText content streams maintain a stack of active BMC/BDC MCID tags.
        // We track the current MCID by listening to RENDER_TEXT / RENDER_IMAGE
        // events and checking hasMcid / getMcid on the render info.
        McidCollector(Map<Integer, float[]> bboxMap, Map<Integer, StringBuilder> textMap) {
            this.bboxMap = bboxMap;
            this.textMap = textMap;
        }

        @Override
        public Set<EventType> getSupportedEvents() {
            Set<EventType> s = new HashSet<>();
            s.add(EventType.RENDER_TEXT);
            s.add(EventType.RENDER_IMAGE);
            return s;
        }

        @Override
        public void eventOccurred(IEventData data, EventType type) {
            if (type == EventType.RENDER_TEXT) {
                TextRenderInfo tri = (TextRenderInfo) data;

                // Collect MCIDs this text run belongs to (including nested spans)
                List<Integer> mcids = new ArrayList<>();
                collectMcidsFromText(tri, mcids);

                if (mcids.isEmpty()) return;

                String text = tri.getText();
                // Get bbox from baseline + ascent lines
                Rectangle bbox = getBboxFromText(tri);
                if (bbox == null) return;

                for (int mcid : mcids) {
                    expandBbox(bboxMap, mcid, bbox);
                    textMap.computeIfAbsent(mcid, k -> new StringBuilder()).append(text);
                }

            } else if (type == EventType.RENDER_IMAGE) {
                ImageRenderInfo iri = (ImageRenderInfo) data;

                List<Integer> mcids = new ArrayList<>();
                collectMcidsFromImage(iri, mcids);
                if (mcids.isEmpty()) return;

                // Compute image bbox from the CTM.
                // The image unit square [0,0,1,1] is transformed by the CTM:
                //   [ a b 0 ]   Matrix indices: I11=0,I12=1, I21=3,I22=4, I31=6,I32=7
                //   [ c d 0 ]
                //   [ e f 1 ]
                // The 4 corners of the unit square map to:
                //   (0,0) -> (e, f)
                //   (1,0) -> (a+e, b+f)
                //   (0,1) -> (c+e, d+f)
                //   (1,1) -> (a+c+e, b+d+f)
                com.itextpdf.kernel.geom.Matrix ctm = iri.getImageCtm();
                float a = ctm.get(com.itextpdf.kernel.geom.Matrix.I11);
                float b = ctm.get(com.itextpdf.kernel.geom.Matrix.I12);
                float c = ctm.get(com.itextpdf.kernel.geom.Matrix.I21);
                float d = ctm.get(com.itextpdf.kernel.geom.Matrix.I22);
                float e = ctm.get(com.itextpdf.kernel.geom.Matrix.I31);
                float f = ctm.get(com.itextpdf.kernel.geom.Matrix.I32);

                float[] xs = {e, a+e, c+e, a+c+e};
                float[] ys = {f, b+f, d+f, b+d+f};
                float x0 = xs[0], x1 = xs[0], y0 = ys[0], y1 = ys[0];
                for (int i = 1; i < 4; i++) {
                    x0 = Math.min(x0, xs[i]); x1 = Math.max(x1, xs[i]);
                    y0 = Math.min(y0, ys[i]); y1 = Math.max(y1, ys[i]);
                }
                Rectangle bbox = new Rectangle(x0, y0, x1-x0, y1-y0);

                for (int mcid : mcids) {
                    expandBbox(bboxMap, mcid, bbox);
                }
            }
        }

        private void collectMcidsFromText(TextRenderInfo tri, List<Integer> mcids) {
            // getMcid() returns -1 when not inside marked content
            int mcid = tri.getMcid();
            if (mcid >= 0 && !mcids.contains(mcid)) mcids.add(mcid);
            // Also check character-level infos for nested marked content
            try {
                for (TextRenderInfo charInfo : tri.getCharacterRenderInfos()) {
                    int cMcid = charInfo.getMcid();
                    if (cMcid >= 0 && !mcids.contains(cMcid)) mcids.add(cMcid);
                }
            } catch (Exception ignored) {}
        }

        private void collectMcidsFromImage(ImageRenderInfo iri, List<Integer> mcids) {
            int mcid = iri.getMcid();
            if (mcid >= 0 && !mcids.contains(mcid)) mcids.add(mcid);
        }

        private Rectangle getBboxFromText(TextRenderInfo tri) {
            try {
                com.itextpdf.kernel.geom.LineSegment baseline = tri.getBaseline();
                com.itextpdf.kernel.geom.LineSegment ascent   = tri.getAscentLine();
                com.itextpdf.kernel.geom.LineSegment descent  = tri.getDescentLine();

                float x0 = Math.min(baseline.getStartPoint().get(0), baseline.getEndPoint().get(0));
                float x1 = Math.max(baseline.getStartPoint().get(0), baseline.getEndPoint().get(0));

                float yBaseline = baseline.getStartPoint().get(1);
                float yAscent   = ascent.getStartPoint().get(1);
                float yDescent  = (descent != null) ? descent.getStartPoint().get(1) : yBaseline;

                float y0 = Math.min(yDescent, yBaseline);
                float y1 = Math.max(yAscent,  yBaseline);

                if (x1 <= x0) x1 = x0 + 1;
                if (y1 <= y0) y1 = y0 + 1;

                return new Rectangle(x0, y0, x1 - x0, y1 - y0);
            } catch (Exception e) {
                return null;
            }
        }

        private void expandBbox(Map<Integer, float[]> map, int mcid, Rectangle r) {
            float rx0 = r.getX();
            float ry0 = r.getY();
            float rx1 = r.getX() + r.getWidth();
            float ry1 = r.getY() + r.getHeight();
            float[] cur = map.get(mcid);
            if (cur == null) {
                map.put(mcid, new float[]{rx0, ry0, rx1, ry1});
            } else {
                cur[0] = Math.min(cur[0], rx0);
                cur[1] = Math.min(cur[1], ry0);
                cur[2] = Math.max(cur[2], rx1);
                cur[3] = Math.max(cur[3], ry1);
            }
        }
    }
}
