package com.accessibility;

import com.itextpdf.io.source.PdfTokenizer;
import com.itextpdf.io.source.RandomAccessSourceFactory;
import com.itextpdf.io.source.RandomAccessFileOrArray;
import com.itextpdf.io.source.ByteArrayOutputStream;
import com.itextpdf.kernel.pdf.PdfArray;
import com.itextpdf.kernel.pdf.PdfDictionary;
import com.itextpdf.kernel.pdf.PdfIndirectReference;
import com.itextpdf.kernel.pdf.PdfName;
import com.itextpdf.kernel.pdf.PdfNumber;
import com.itextpdf.kernel.pdf.PdfObject;
import com.itextpdf.kernel.pdf.PdfPage;
import com.itextpdf.kernel.pdf.PdfStream;
import com.itextpdf.kernel.pdf.PdfString;
import com.itextpdf.kernel.pdf.canvas.parser.util.PdfCanvasParser;
import com.itextpdf.kernel.pdf.tagutils.TagReference;
import com.itextpdf.kernel.pdf.tagutils.TagTreePointer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.accessibility.PipelineModels.TaggedRegion;
import com.accessibility.PipelineModels.RenderTask;

/**
 * Walks a page's content stream simulating the graphics state. Outputs:
 *   - textBlocks:  groups of consecutive text operators with bbox + font size
 *   - imageBlocks: bbox of each Do operator (XObject draw)
 *   - existingTagged: bbox of each BDC<MCID>...EMC or BMC...EMC region
 *
 * Also contains shared content-stream parsing & serialization utilities
 * used across Stage2Ocr, Stage3, and Stage6.
 */
class ContentStreamWalker {
    final List<TextBlock> textBlocks = new ArrayList<>();
    final List<ImageBlock> imageBlocks = new ArrayList<>();
    final List<TaggedRegion> existingTagged = new ArrayList<>();
    private com.itextpdf.kernel.pdf.PdfResources pageResources;

    void walk(PdfPage page) throws IOException {
        byte[] bytes = page.getContentBytes();
        if (bytes == null || bytes.length == 0) return;

        pageResources = safePageResources(page);
        List<List<PdfObject>> ops = parseOperators(bytes, pageResources);

        double[] ctm = {1,0,0,1,0,0};
        java.util.Deque<double[]> ctmStack = new java.util.ArrayDeque<>();
        ctmStack.push(ctm.clone());
        double[] tm = {1,0,0,1,0,0};
        double[] tlm = {1,0,0,1,0,0};
        double currentFontSize = 0;
        TextBlock currentBlock = null;
        double lastY = Double.NaN;

        // For tagged-region tracking
        java.util.Deque<TaggedRegion> tagStack = new java.util.ArrayDeque<>();

        // For vector-graphics region detection:
        double pathMinX = Double.POSITIVE_INFINITY, pathMinY = Double.POSITIVE_INFINITY;
        double pathMaxX = Double.NEGATIVE_INFINITY, pathMaxY = Double.NEGATIVE_INFINITY;
        boolean pathHasPoints = false;
        List<double[]> vectorPaints = new ArrayList<>();   // [x0,y0,x1,y1]

        // Clip-path tracking
        java.util.Deque<double[]> clipStack = new java.util.ArrayDeque<>();
        clipStack.push(new double[]{-Double.MAX_VALUE, -Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE});
        boolean pendingClip = false;

        for (List<PdfObject> op : ops) {
            String name = ((com.itextpdf.kernel.pdf.PdfLiteral) op.get(op.size() - 1)).toString();
            int n = op.size() - 1;

            switch (name) {
                case "q":
                    ctmStack.push(ctmStack.peek().clone());
                    clipStack.push(clipStack.peek().clone());
                    break;
                case "Q":
                    if (ctmStack.size() > 1) ctmStack.pop();
                    if (clipStack.size() > 1) clipStack.pop();
                    break;
                case "cm":
                    if (n == 6) {
                        double[] m = new double[6];
                        for (int k = 0; k < 6; k++) m[k] = asDouble(op.get(k));
                        ctmStack.push(matMult(m, ctmStack.pop()));
                    }
                    break;
                case "BT":
                    tm = new double[]{1,0,0,1,0,0};
                    tlm = tm.clone();
                    break;
                case "Tm":
                    if (n == 6) {
                        for (int k = 0; k < 6; k++) tm[k] = asDouble(op.get(k));
                        tlm = tm.clone();
                    }
                    break;
                case "Td": case "TD":
                    if (n == 2) {
                        double[] tr = {1,0,0,1, asDouble(op.get(0)), asDouble(op.get(1))};
                        tlm = matMult(tr, tlm);
                        tm = tlm.clone();
                    }
                    break;
                case "T*":
                    // simplified: no leading tracking
                    break;
                case "Tf":
                    if (n >= 2) currentFontSize = asDouble(op.get(1));
                    break;
                case "W": case "W*":
                    pendingClip = true;
                    break;
                case "Tj": case "TJ": case "'": case "\"": {
                    double[] effective = matMult(tm, ctmStack.peek());
                    double x = effective[4], y = effective[5];
                    double scale = Math.sqrt(Math.abs(
                        ctmStack.peek()[0] * ctmStack.peek()[3]
                        - ctmStack.peek()[1] * ctmStack.peek()[2]));
                    double fs = currentFontSize * scale;
                    String chunk = extractText(op);
                    boolean fontJump = currentBlock != null && currentBlock.sampleCount > 0
                        && currentBlock.avgFontSize > 0 && fs > 0
                        && Math.abs(fs - currentBlock.avgFontSize) / currentBlock.avgFontSize > 0.20;
                    if (currentBlock == null || fontJump || Math.abs(y - lastY) > Math.max(fs * 1.15, 4)) {
                        if (currentBlock != null && currentBlock.text().length() > 0) {
                            textBlocks.add(currentBlock);
                        }
                        currentBlock = new TextBlock();
                    }
                    currentBlock.extend(x, y, fs, chunk);
                    if (chunk != null && !chunk.isEmpty()) {
                        currentBlock.extend(x + fs * 0.5 * chunk.length(), y + fs, fs, null);
                    }
                    if (!tagStack.isEmpty()) {
                        TaggedRegion top = tagStack.peek();
                        double tw = (chunk != null && !chunk.isEmpty())
                            ? fs * 0.5 * chunk.length()
                            : fs;
                        top.x0 = Math.min(top.x0, x);
                        top.y0 = Math.min(top.y0, y);
                        top.x1 = Math.max(top.x1, x + tw);
                        top.y1 = Math.max(top.y1, y + fs);
                    }
                    lastY = y;
                    break;
                }
                case "Do": {
                    double[] c = ctmStack.peek();
                    double bx0 = c[4], by0 = c[5];
                    double bx1 = c[4] + Math.abs(c[0]) + Math.abs(c[2]);
                    double by1 = c[5] + Math.abs(c[1]) + Math.abs(c[3]);
                    boolean isForm = false;
                    if (n >= 1 && op.get(0) instanceof PdfName && pageResources != null) {
                        try {
                            PdfDictionary xobjs = pageResources.getResource(PdfName.XObject);
                            if (xobjs != null) {
                                PdfObject xref = xobjs.get((PdfName) op.get(0));
                                if (xref instanceof PdfIndirectReference)
                                    xref = ((PdfIndirectReference) xref).getRefersTo(true);
                                if (xref instanceof PdfStream) {
                                    PdfStream xs = (PdfStream) xref;
                                    if (PdfName.Form.equals(xs.getAsName(PdfName.Subtype))) {
                                        isForm = true;
                                        PdfArray bboxArr = xs.getAsArray(PdfName.BBox);
                                        if (bboxArr != null && bboxArr.size() >= 4) {
                                            double fx0 = bboxArr.getAsNumber(0).doubleValue();
                                            double fy0 = bboxArr.getAsNumber(1).doubleValue();
                                            double fx1 = bboxArr.getAsNumber(2).doubleValue();
                                            double fy1 = bboxArr.getAsNumber(3).doubleValue();
                                            double[] fm = {1,0,0,1,0,0};
                                            PdfArray matArr = xs.getAsArray(PdfName.Matrix);
                                            if (matArr != null && matArr.size() >= 6)
                                                for (int k=0;k<6;k++) fm[k]=matArr.getAsNumber(k).doubleValue();
                                            double[] combined = matMult(fm, c);
                                            double minX=Double.MAX_VALUE, minY=Double.MAX_VALUE;
                                            double maxX=-Double.MAX_VALUE, maxY=-Double.MAX_VALUE;
                                            double[][] corners = {{fx0,fy0},{fx1,fy0},{fx0,fy1},{fx1,fy1}};
                                            for (double[] pt : corners) {
                                                double px = pt[0]*combined[0]+pt[1]*combined[2]+combined[4];
                                                double py = pt[0]*combined[1]+pt[1]*combined[3]+combined[5];
                                                minX=Math.min(minX,px); maxX=Math.max(maxX,px);
                                                minY=Math.min(minY,py); maxY=Math.max(maxY,py);
                                            }
                                            bx0=minX; by0=minY; bx1=maxX; by1=maxY;
                                        }
                                    }
                                }
                            }
                        } catch (Exception ignore) {}
                    }
                    double opX0 = bx0, opY0 = by0, opX1 = bx1, opY1 = by1;
                    if (!clipStack.isEmpty()) {
                        double[] clip = clipStack.peek();
                        bx0 = Math.max(bx0, clip[0]);
                        by0 = Math.max(by0, clip[1]);
                        bx1 = Math.min(bx1, clip[2]);
                        by1 = Math.min(by1, clip[3]);
                    }
                    if (bx1 - bx0 > 8 && by1 - by0 > 8) {
                        ImageBlock ib = new ImageBlock();
                        ib.x0=bx0; ib.y0=by0; ib.x1=bx1; ib.y1=by1;
                        ib.opX0=opX0; ib.opY0=opY0; ib.opX1=opX1; ib.opY1=opY1;
                        ib.isFormXObject = isForm;
                        imageBlocks.add(ib);
                        if (!tagStack.isEmpty()) {
                            TaggedRegion top = tagStack.peek();
                            top.x0 = Math.min(top.x0, bx0);
                            top.y0 = Math.min(top.y0, by0);
                            top.x1 = Math.max(top.x1, bx1);
                            top.y1 = Math.max(top.y1, by1);
                        }
                    }
                    break;
                }
                case "BDC": {
                    TaggedRegion tr = new TaggedRegion();
                    tr.x0 = Double.POSITIVE_INFINITY; tr.y0 = Double.POSITIVE_INFINITY;
                    tr.x1 = Double.NEGATIVE_INFINITY; tr.y1 = Double.NEGATIVE_INFINITY;
                    if (n >= 2) {
                        PdfDictionary props = null;
                        if (op.get(1) instanceof PdfDictionary) {
                            props = (PdfDictionary) op.get(1);
                        } else if (op.get(1) instanceof PdfName && pageResources != null) {
                            try {
                                PdfDictionary propsDict = pageResources.getResource(PdfName.Properties);
                                if (propsDict != null) {
                                    PdfObject entry = propsDict.get((PdfName) op.get(1));
                                    if (entry instanceof PdfIndirectReference)
                                        entry = ((PdfIndirectReference) entry).getRefersTo(true);
                                    if (entry instanceof PdfDictionary) props = (PdfDictionary) entry;
                                }
                            } catch (Exception ignore) {}
                        }
                        if (props != null) {
                            PdfNumber mcid = props.getAsNumber(PdfName.MCID);
                            if (mcid != null) tr.mcid = mcid.intValue();
                        }
                    }
                    tagStack.push(tr);
                    break;
                }
                case "BMC": {
                    TaggedRegion tr = new TaggedRegion();
                    tr.x0 = Double.POSITIVE_INFINITY; tr.y0 = Double.POSITIVE_INFINITY;
                    tr.x1 = Double.NEGATIVE_INFINITY; tr.y1 = Double.NEGATIVE_INFINITY;
                    if (n >= 1 && "Artifact".equals(stripSlash(op.get(0).toString()))) {
                        tr.isArtifact = true;
                    }
                    tagStack.push(tr);
                    break;
                }
                case "EMC":
                    if (!tagStack.isEmpty()) {
                        TaggedRegion tr = tagStack.pop();
                        if (tr.x0 < tr.x1 && tr.y0 < tr.y1) {
                            existingTagged.add(tr);
                            if (!tagStack.isEmpty()) {
                                TaggedRegion parent = tagStack.peek();
                                parent.x0 = Math.min(parent.x0, tr.x0);
                                parent.y0 = Math.min(parent.y0, tr.y0);
                                parent.x1 = Math.max(parent.x1, tr.x1);
                                parent.y1 = Math.max(parent.y1, tr.y1);
                            }
                        }
                    }
                    break;

                // ---- Path construction: accumulate transformed points ----
                case "m": case "l":
                    if (n >= 2) {
                        double[] cm = ctmStack.peek();
                        double x = asDouble(op.get(0)), y = asDouble(op.get(1));
                        double tx = x * cm[0] + y * cm[2] + cm[4];
                        double ty = x * cm[1] + y * cm[3] + cm[5];
                        pathMinX = Math.min(pathMinX, tx); pathMaxX = Math.max(pathMaxX, tx);
                        pathMinY = Math.min(pathMinY, ty); pathMaxY = Math.max(pathMaxY, ty);
                        pathHasPoints = true;
                    }
                    break;
                case "c":
                    if (n >= 6) {
                        double[] cm = ctmStack.peek();
                        for (int i = 0; i < 6; i += 2) {
                            double x = asDouble(op.get(i)), y = asDouble(op.get(i + 1));
                            double tx = x * cm[0] + y * cm[2] + cm[4];
                            double ty = x * cm[1] + y * cm[3] + cm[5];
                            pathMinX = Math.min(pathMinX, tx); pathMaxX = Math.max(pathMaxX, tx);
                            pathMinY = Math.min(pathMinY, ty); pathMaxY = Math.max(pathMaxY, ty);
                        }
                        pathHasPoints = true;
                    }
                    break;
                case "v": case "y":
                    if (n >= 4) {
                        double[] cm = ctmStack.peek();
                        for (int i = 0; i < 4; i += 2) {
                            double x = asDouble(op.get(i)), y = asDouble(op.get(i + 1));
                            double tx = x * cm[0] + y * cm[2] + cm[4];
                            double ty = x * cm[1] + y * cm[3] + cm[5];
                            pathMinX = Math.min(pathMinX, tx); pathMaxX = Math.max(pathMaxX, tx);
                            pathMinY = Math.min(pathMinY, ty); pathMaxY = Math.max(pathMaxY, ty);
                        }
                        pathHasPoints = true;
                    }
                    break;
                case "re":
                    if (n >= 4) {
                        double[] cm = ctmStack.peek();
                        double rx = asDouble(op.get(0)), ry = asDouble(op.get(1));
                        double rw = asDouble(op.get(2)), rh = asDouble(op.get(3));
                        double[][] corners = {{rx, ry}, {rx + rw, ry}, {rx, ry + rh}, {rx + rw, ry + rh}};
                        for (double[] pt : corners) {
                            double tx = pt[0] * cm[0] + pt[1] * cm[2] + cm[4];
                            double ty = pt[0] * cm[1] + pt[1] * cm[3] + cm[5];
                            pathMinX = Math.min(pathMinX, tx); pathMaxX = Math.max(pathMaxX, tx);
                            pathMinY = Math.min(pathMinY, ty); pathMaxY = Math.max(pathMaxY, ty);
                        }
                        pathHasPoints = true;
                    }
                    break;
                case "h":
                    // closepath — no new point
                    break;

                // ---- Paint ops: emit the current path's bbox, then reset ----
                case "S": case "s": case "f": case "F": case "f*":
                case "B": case "B*": case "b": case "b*": case "n": {
                    if (pathHasPoints && pathMaxX > pathMinX && pathMaxY > pathMinY) {
                        if ("n".equals(name)) {
                            if (pendingClip) {
                                double[] cur = clipStack.peek().clone();
                                cur[0] = Math.max(cur[0], pathMinX);
                                cur[1] = Math.max(cur[1], pathMinY);
                                cur[2] = Math.min(cur[2], pathMaxX);
                                cur[3] = Math.min(cur[3], pathMaxY);
                                clipStack.pop(); clipStack.push(cur);
                            }
                        } else {
                            vectorPaints.add(new double[]{pathMinX, pathMinY, pathMaxX, pathMaxY});
                            if (!tagStack.isEmpty()) {
                                TaggedRegion top = tagStack.peek();
                                top.x0 = Math.min(top.x0, pathMinX);
                                top.y0 = Math.min(top.y0, pathMinY);
                                top.x1 = Math.max(top.x1, pathMaxX);
                                top.y1 = Math.max(top.y1, pathMaxY);
                            }
                        }
                    }
                    pendingClip = false;
                    pathMinX = Double.POSITIVE_INFINITY; pathMinY = Double.POSITIVE_INFINITY;
                    pathMaxX = Double.NEGATIVE_INFINITY; pathMaxY = Double.NEGATIVE_INFINITY;
                    pathHasPoints = false;
                    break;
                }

                default:
                    break;
            }
        }
        if (currentBlock != null && currentBlock.text().length() > 0) textBlocks.add(currentBlock);

        for (double[] r : clusterVectorPaints(vectorPaints)) {
            ImageBlock ib = new ImageBlock();
            ib.x0 = r[0]; ib.y0 = r[1]; ib.x1 = r[2]; ib.y1 = r[3];
            imageBlocks.add(ib);
        }

        deduplicateImageBlocks();
    }

    /** Remove duplicate/nested imageBlocks in-place. */
    void deduplicateImageBlocks() {
        List<ImageBlock> deduped = new ArrayList<>();
        for (ImageBlock candidate : imageBlocks) {
            boolean isDuplicate = false;
            for (ImageBlock kept : deduped) {
                if (Math.abs(candidate.x0 - kept.x0) <= 3 && Math.abs(candidate.y0 - kept.y0) <= 3
                        && Math.abs(candidate.x1 - kept.x1) <= 3 && Math.abs(candidate.y1 - kept.y1) <= 3) {
                    isDuplicate = true;
                    break;
                }
                if (candidate.x0 >= kept.x0 - 3 && candidate.y0 >= kept.y0 - 3
                        && candidate.x1 <= kept.x1 + 3 && candidate.y1 <= kept.y1 + 3) {
                    isDuplicate = true;
                    break;
                }
            }
            if (!isDuplicate) deduped.add(candidate);
        }
        imageBlocks.clear();
        imageBlocks.addAll(deduped);
    }

    private List<double[]> clusterVectorPaints(List<double[]> paints) {
        double MIN_PAINT = 10.0;
        double MERGE_GAP = 8.0;
        double MIN_FIG_SIZE = 14.0;
        double PAGE_SPAN = 540.0;

        List<double[]> seeds = new ArrayList<>();
        for (double[] p : paints) {
            double w = p[2] - p[0], h = p[3] - p[1];
            if (w < MIN_PAINT && h < MIN_PAINT) continue;
            if (w > PAGE_SPAN && h > PAGE_SPAN * 0.7) continue;
            seeds.add(p.clone());
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            outer:
            for (int i = 0; i < seeds.size(); i++) {
                for (int j = i + 1; j < seeds.size(); j++) {
                    if (closeOrOverlap(seeds.get(i), seeds.get(j), MERGE_GAP)) {
                        seeds.set(i, unionBox(seeds.get(i), seeds.get(j)));
                        seeds.remove(j);
                        changed = true;
                        break outer;
                    }
                }
            }
        }
        List<double[]> out = new ArrayList<>();
        for (double[] r : seeds) {
            if (r[2] - r[0] >= MIN_FIG_SIZE && r[3] - r[1] >= MIN_FIG_SIZE) out.add(r);
        }
        return out;
    }

    private static boolean closeOrOverlap(double[] a, double[] b, double gap) {
        return !(a[2] + gap < b[0] || b[2] + gap < a[0] || a[3] + gap < b[1] || b[3] + gap < a[1]);
    }

    private static double[] unionBox(double[] a, double[] b) {
        return new double[]{Math.min(a[0], b[0]), Math.min(a[1], b[1]),
                            Math.max(a[2], b[2]), Math.max(a[3], b[3])};
    }

    private String extractText(List<PdfObject> op) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < op.size() - 1; i++) {
            PdfObject o = op.get(i);
            if (o instanceof PdfString) sb.append(((PdfString) o).toUnicodeString());
            else if (o instanceof com.itextpdf.kernel.pdf.PdfArray) {
                for (PdfObject inner : (com.itextpdf.kernel.pdf.PdfArray) o) {
                    if (inner instanceof PdfString) sb.append(((PdfString) inner).toUnicodeString());
                }
            }
        }
        return sb.toString();
    }

    private static String stripSlash(String s) {
        return s.startsWith("/") ? s.substring(1) : s;
    }

    // ========================================================================
    // Inner classes: TextBlock, ImageBlock
    // ========================================================================

    static class TextBlock {
        double x0 = Double.POSITIVE_INFINITY, y0 = Double.POSITIVE_INFINITY;
        double x1 = Double.NEGATIVE_INFINITY, y1 = Double.NEGATIVE_INFINITY;
        StringBuilder text = new StringBuilder();
        double avgFontSize;
        int sampleCount;

        void extend(double x, double y, double fontSize, String chunk) {
            x0 = Math.min(x0, x); y0 = Math.min(y0, y);
            x1 = Math.max(x1, x); y1 = Math.max(y1, y);
            if (chunk != null) text.append(chunk);
            if (fontSize > 0) {
                avgFontSize = (avgFontSize * sampleCount + fontSize) / (sampleCount + 1);
                sampleCount++;
            }
        }
        @Override public String toString() { return "TB[" + text + " @ " + x0 + "," + y0 + "]"; }
        String text() { return text.toString().trim(); }
    }

    static class ImageBlock {
        double x0, y0, x1, y1;
        double opX0, opY0, opX1, opY1;
        boolean isFormXObject = false;
    }

    // ========================================================================
    // Shared static utilities (content-stream parsing & serialization,
    // matrix math, PDF object writing) — used by Stage2Ocr, Stage3, Stage6.
    // ========================================================================

    /** Parse a content stream into a list of operations. Each operation is a list of PdfObjects ending with a PdfLiteral (the operator). */
    static List<List<PdfObject>> parseOperators(byte[] bytes) throws IOException {
        return parseOperators(bytes, new com.itextpdf.kernel.pdf.PdfResources(new PdfDictionary()));
    }

    static List<List<PdfObject>> parseOperators(byte[] bytes, com.itextpdf.kernel.pdf.PdfResources resources) throws IOException {
        PdfTokenizer tokenizer = new PdfTokenizer(
            new RandomAccessFileOrArray(
                new RandomAccessSourceFactory().createSource(bytes)));
        PdfCanvasParser parser = new PdfCanvasParser(tokenizer, resources);
        List<List<PdfObject>> result = new ArrayList<>();
        List<PdfObject> operands = new ArrayList<>();
        while ((operands = parser.parse(operands)) != null && !operands.isEmpty()) {
            result.add(new ArrayList<>(operands));
        }
        return result;
    }

    /** Get page resources safely; returns empty PdfResources if page has no /Resources dict. */
    static com.itextpdf.kernel.pdf.PdfResources safePageResources(PdfPage page) {
        try {
            PdfDictionary rd = page.getPdfObject().getAsDictionary(PdfName.Resources);
            return new com.itextpdf.kernel.pdf.PdfResources(rd != null ? rd : new PdfDictionary());
        } catch (Exception e) {
            return new com.itextpdf.kernel.pdf.PdfResources(new PdfDictionary());
        }
    }

    /** Matrix multiply: result = a * b (PDF convention: row vectors, left-to-right). */
    static double[] matMult(double[] a, double[] b) {
        return new double[]{
            a[0]*b[0] + a[1]*b[2],
            a[0]*b[1] + a[1]*b[3],
            a[2]*b[0] + a[3]*b[2],
            a[2]*b[1] + a[3]*b[3],
            a[4]*b[0] + a[5]*b[2] + b[4],
            a[4]*b[1] + a[5]*b[3] + b[5],
        };
    }

    static double asDouble(PdfObject o) {
        if (o instanceof PdfNumber) return ((PdfNumber) o).doubleValue();
        try { return Double.parseDouble(o.toString()); } catch (Exception e) { return 0; }
    }

    /** Convert a tagged PDF role string to a StandardRoles constant name. */
    static String toRole(String t) {
        switch (t) {
            case "H1": return com.itextpdf.kernel.pdf.tagging.StandardRoles.H1;
            case "H2": return com.itextpdf.kernel.pdf.tagging.StandardRoles.H2;
            case "H3": return com.itextpdf.kernel.pdf.tagging.StandardRoles.H3;
            case "H4": return com.itextpdf.kernel.pdf.tagging.StandardRoles.H4;
            case "H5": return com.itextpdf.kernel.pdf.tagging.StandardRoles.H5;
            case "H6": return com.itextpdf.kernel.pdf.tagging.StandardRoles.H6;
            case "Figure": return com.itextpdf.kernel.pdf.tagging.StandardRoles.FIGURE;
            case "LI": return com.itextpdf.kernel.pdf.tagging.StandardRoles.LI;
            case "Artifact": return com.itextpdf.kernel.pdf.tagging.StandardRoles.ARTIFACT;
            case "P":
            default: return com.itextpdf.kernel.pdf.tagging.StandardRoles.P;
        }
    }

    /**
     * Allocate a fresh MCID for the current tag pointer position.
     */
    static int obtainMcid(TagTreePointer tp) {
        TagReference ref = tp.getTagReference();
        return ref.createNextMcid();
    }

    /** Encode a string as a PDF hex string in UTF-16BE with BOM, for use as ActualText. */
    static String toUtf16BeHex(String text) {
        if (text == null || text.isEmpty()) return "<FEFF>";
        if (text.length() > 1000) text = text.substring(0, 1000);
        byte[] bytes = text.getBytes(StandardCharsets.UTF_16BE);
        StringBuilder sb = new StringBuilder("<FEFF");
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02X", b & 0xFF));
        sb.append(">");
        return sb.toString();
    }

    static void writeAscii(ByteArrayOutputStream out, String s) throws IOException {
        out.write(s.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
    }

    static void writeOperator(ByteArrayOutputStream out, List<PdfObject> op) throws IOException {
        String opName = op.get(op.size() - 1).toString();
        // iText returns inline images as [PdfStream, PdfLiteral("EI")].
        // Writing PdfStream via toString() produces garbage — emit proper BI...ID...data...EI.
        if ("EI".equals(opName) && op.size() >= 2
                && op.get(0) instanceof com.itextpdf.kernel.pdf.PdfStream) {
            writeInlineImage(out, (com.itextpdf.kernel.pdf.PdfStream) op.get(0));
            return;
        }
        for (int i = 0; i < op.size() - 1; i++) {
            writePdfObject(out, op.get(i));
            out.write(' ');
        }
        writeAscii(out, opName);
        out.write('\n');
    }

    static void writeInlineImage(ByteArrayOutputStream out,
            com.itextpdf.kernel.pdf.PdfStream imgStream) throws IOException {
        writeAscii(out, "BI\n");
        for (PdfName key : imgStream.keySet()) {
            if (PdfName.Length.equals(key)) continue; // Length not used in inline images
            writeAscii(out, key.toString());
            out.write(' ');
            writePdfObject(out, imgStream.get(key));
            out.write('\n');
        }
        writeAscii(out, "ID\n");
        try {
            byte[] data = imgStream.getBytes(false); // raw encoded bytes, don't decompress
            if (data != null) out.write(data);
        } catch (Exception e) {
            // fallback: try decoded bytes
            try { byte[] d = imgStream.getBytes(); if (d != null) out.write(d); }
            catch (Exception ignored) {}
        }
        out.write('\n');
        writeAscii(out, "EI\n");
    }

    static void writePdfObject(ByteArrayOutputStream out, PdfObject o) throws IOException {
        if (o instanceof PdfNumber) {
            writeAscii(out, o.toString());
        } else if (o instanceof PdfString) {
            writePdfString(out, (PdfString) o);
        } else if (o instanceof PdfName) {
            writeAscii(out, o.toString());
        } else if (o instanceof PdfDictionary) {
            writeAscii(out, "<<");
            PdfDictionary d = (PdfDictionary) o;
            for (PdfName key : d.keySet()) {
                writeAscii(out, " ");
                writeAscii(out, key.toString());
                writeAscii(out, " ");
                writePdfObject(out, d.get(key));
            }
            writeAscii(out, " >>");
        } else if (o instanceof com.itextpdf.kernel.pdf.PdfArray) {
            writeAscii(out, "[");
            for (PdfObject inner : (com.itextpdf.kernel.pdf.PdfArray) o) {
                writeAscii(out, " ");
                writePdfObject(out, inner);
            }
            writeAscii(out, " ]");
        } else if (o instanceof com.itextpdf.kernel.pdf.PdfBoolean) {
            writeAscii(out, o.toString());
        } else if (o instanceof com.itextpdf.kernel.pdf.PdfNull) {
            writeAscii(out, "null");
        } else {
            writeAscii(out, o.toString());
        }
    }

    /** Write a PdfString in valid PDF syntax. */
    static void writePdfString(ByteArrayOutputStream out, PdfString s) throws IOException {
        byte[] bytes = s.getValueBytes();
        if (s.isHexWriting()) {
            out.write('<');
            for (byte b : bytes) writeAscii(out, String.format("%02X", b & 0xFF));
            out.write('>');
        } else {
            out.write('(');
            for (byte b : bytes) {
                int u = b & 0xFF;
                switch (u) {
                    case '(':  out.write('\\'); out.write('('); break;
                    case ')':  out.write('\\'); out.write(')'); break;
                    case '\\': out.write('\\'); out.write('\\'); break;
                    case '\n': out.write('\\'); out.write('n'); break;
                    case '\r': out.write('\\'); out.write('r'); break;
                    case '\t': out.write('\\'); out.write('t'); break;
                    case '\b': out.write('\\'); out.write('b'); break;
                    case '\f': out.write('\\'); out.write('f'); break;
                    default:   out.write(u);
                }
            }
            out.write(')');
        }
    }
}
