package com.accessibility;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.itextpdf.kernel.pdf.PdfArray;
import com.itextpdf.kernel.pdf.PdfDictionary;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfName;
import com.itextpdf.kernel.pdf.PdfNumber;
import com.itextpdf.kernel.pdf.PdfObject;
import com.itextpdf.kernel.pdf.PdfPage;
import com.itextpdf.kernel.pdf.PdfReader;
import com.itextpdf.kernel.pdf.PdfString;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.accessibility.PipelineModels.PipelinePaths;
import com.accessibility.PipelineModels.TaggedRegion;
import com.accessibility.ContentStreamWalker.ImageBlock;

/**
 * Stage 1: Inspect the input PDF and produce 01_inspection.json.
 */
class Stage1Inspect {

    static void stage1Inspect(PipelinePaths paths) throws IOException {
        System.out.println("\n[Stage 1] Inspecting " + paths.inputPdf.getFileName());
        boolean isScanned = false;
        boolean tagged = false;
        try (PdfReader reader = new PdfReader(paths.inputPdf.toString());
             PdfDocument doc  = new PdfDocument(reader)) {
            int pages = doc.getNumberOfPages();
            tagged = doc.isTagged();
            int topLevelTags = (tagged && doc.getStructTreeRoot() != null)
                ? doc.getStructTreeRoot().getKids().size() : 0;
            int totalStructElements = tagged ? countStructElements(doc.getStructTreeRoot().getPdfObject(), 0) : 0;

            System.out.println("  Pages:               " + pages);
            System.out.println("  Has StructTree:      " + tagged);
            System.out.println("  Top-level tags:      " + topLevelTags);
            System.out.println("  Total struct elems:  " + totalStructElements);

            isScanned = detectScanned(doc);
            System.out.println("  Scanned PDF:         " + isScanned);

            String tagStatus;
            if (!tagged)                       tagStatus = "untagged";
            else if (totalStructElements == 0) tagStatus = "struct-tree-empty";
            else                               tagStatus = "tagged-needs-analysis";

            // Document metadata
            com.itextpdf.kernel.pdf.PdfDocumentInfo info = doc.getDocumentInfo();
            String title    = info.getTitle()    != null ? info.getTitle()    : "";
            String author   = info.getAuthor()   != null ? info.getAuthor()   : "";
            String creator  = info.getCreator()  != null ? info.getCreator()  : "";
            String producer = info.getProducer() != null ? info.getProducer() : "";
            PdfString langStr = doc.getCatalog().getPdfObject().getAsString(PdfName.Lang);
            String language = langStr != null ? langStr.toUnicodeString() : "";
            long fileSize = paths.inputPdf.toFile().length();

            // Fonts
            Set<String> fontNames = new java.util.LinkedHashSet<>();
            for (int p = 1; p <= pages; p++) {
                try {
                    PdfDictionary res = doc.getPage(p).getResources().getPdfObject();
                    PdfDictionary fonts = res.getAsDictionary(PdfName.Font);
                    if (fonts != null) {
                        for (PdfName key : fonts.keySet()) {
                            PdfDictionary fd = fonts.getAsDictionary(key);
                            if (fd != null) {
                                PdfName fn = fd.getAsName(PdfName.BaseFont);
                                if (fn != null) fontNames.add(fn.getValue());
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }

            // Tag type counts
            Map<String, Integer> tagTypeCounts = new TreeMap<>();
            if (tagged) collectTagTypeCounts(doc.getStructTreeRoot().getPdfObject(), tagTypeCounts, 0);

            // Page profiles
            Map<Integer, Integer> structPerPage = new HashMap<>();
            if (tagged) collectStructPerPage(doc.getStructTreeRoot().getPdfObject(), doc, structPerPage, 0);

            List<Map<String, Object>> pageProfiles = new ArrayList<>();
            for (int p = 1; p <= pages; p++) {
                PdfPage pg = doc.getPage(p);
                com.itextpdf.kernel.geom.Rectangle mb = pg.getMediaBox();
                Map<String, Object> pp = new LinkedHashMap<>();
                pp.put("page", p);
                pp.put("width",  Math.round(mb.getWidth()  * 10.0) / 10.0);
                pp.put("height", Math.round(mb.getHeight() * 10.0) / 10.0);
                pp.put("structElements", structPerPage.getOrDefault(p, 0));
                pageProfiles.add(pp);
            }

            // Heading outline
            List<Map<String, Object>> headings = new ArrayList<>();
            if (tagged) collectHeadingOutline(doc.getStructTreeRoot().getPdfObject(), doc, headings, 0);

            // Build snapshot
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("fileName",           paths.inputPdf.getFileName().toString());
            snapshot.put("fileSize",            fileSize);
            snapshot.put("pages",               pages);
            snapshot.put("tagged",              tagged);
            snapshot.put("isScanned",           isScanned);
            snapshot.put("tagStatus",           tagStatus);
            snapshot.put("totalStructElements", totalStructElements);
            snapshot.put("topLevelTags",        topLevelTags);
            snapshot.put("untaggedItemsFound",  0);
            snapshot.put("pagesWithGaps",       new ArrayList<>());
            snapshot.put("language",            language);
            snapshot.put("title",               title);
            snapshot.put("author",              author);
            snapshot.put("creator",             creator);
            snapshot.put("producer",            producer);
            snapshot.put("fonts",               new ArrayList<>(fontNames));
            snapshot.put("tagTypeCounts",       tagTypeCounts);
            snapshot.put("headingOutline",      headings);
            snapshot.put("pageProfiles",        pageProfiles);

            new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
                .writeValue(paths.inspectionJson.toFile(), snapshot);
        }
        System.out.println("  Output: " + paths.inspectionJson);
        System.out.println("[PDF Type] " + (isScanned ? "scanned" : (tagged ? "tagged" : "normal")));
    }

    static boolean detectScanned(PdfDocument doc) {
        int pages = doc.getNumberOfPages();
        int sample = Math.min(pages, 5);
        int pagesWithText = 0, pagesWithLargeImage = 0;
        for (int i = 1; i <= sample; i++) {
            try {
                ContentStreamWalker w = new ContentStreamWalker();
                w.walk(doc.getPage(i));
                int chars = w.textBlocks.stream().mapToInt(tb -> tb.text().length()).sum();
                if (chars > 20) pagesWithText++;
                double pw = doc.getPage(i).getMediaBox().getWidth();
                double ph = doc.getPage(i).getMediaBox().getHeight();
                double pageArea = pw * ph;
                for (ImageBlock ib : w.imageBlocks) {
                    if ((ib.x1 - ib.x0) * (ib.y1 - ib.y0) > pageArea * 0.4) {
                        pagesWithLargeImage++; break;
                    }
                }
            } catch (Exception ignored) {}
        }
        return pagesWithText == 0 && pagesWithLargeImage >= Math.max(1, sample / 2);
    }

    /** Recursively counts all struct elements in the tag tree. */
    static int countStructElements(PdfObject obj, int depth) {
        if (depth > 50) return 0;
        if (obj instanceof com.itextpdf.kernel.pdf.PdfIndirectReference)
            obj = ((com.itextpdf.kernel.pdf.PdfIndirectReference) obj).getRefersTo(true);
        if (!(obj instanceof PdfDictionary)) return 0;
        PdfDictionary d = (PdfDictionary) obj;
        int count = 1;
        PdfObject k = d.get(PdfName.K);
        if (k instanceof com.itextpdf.kernel.pdf.PdfArray) {
            com.itextpdf.kernel.pdf.PdfArray arr = (com.itextpdf.kernel.pdf.PdfArray) k;
            for (int i = 0; i < arr.size(); i++)
                count += countStructElements(arr.get(i), depth + 1);
        } else if (k instanceof PdfDictionary || k instanceof com.itextpdf.kernel.pdf.PdfIndirectReference) {
            count += countStructElements(k, depth + 1);
        }
        return count;
    }

    /** Counts struct elements per page number into the provided map. */
    static void collectStructPerPage(PdfObject obj, PdfDocument doc,
            Map<Integer, Integer> out, int depth) {
        if (depth > 50) return;
        if (obj instanceof com.itextpdf.kernel.pdf.PdfIndirectReference)
            obj = ((com.itextpdf.kernel.pdf.PdfIndirectReference) obj).getRefersTo(true);
        if (!(obj instanceof PdfDictionary)) return;
        PdfDictionary d = (PdfDictionary) obj;
        PdfDictionary pgDict = d.getAsDictionary(PdfName.Pg);
        if (pgDict != null) {
            int pageNum = doc.getPageNumber(pgDict);
            if (pageNum > 0) out.merge(pageNum, 1, Integer::sum);
        }
        PdfObject k = d.get(PdfName.K);
        if (k instanceof com.itextpdf.kernel.pdf.PdfArray) {
            com.itextpdf.kernel.pdf.PdfArray arr = (com.itextpdf.kernel.pdf.PdfArray) k;
            for (int i = 0; i < arr.size(); i++) collectStructPerPage(arr.get(i), doc, out, depth + 1);
        } else if (k instanceof PdfDictionary || k instanceof com.itextpdf.kernel.pdf.PdfIndirectReference) {
            collectStructPerPage(k, doc, out, depth + 1);
        }
    }

    /** Collects heading entries (H1-H6) from the struct tree in document order, with text. */
    static void collectHeadingOutline(PdfObject obj, PdfDocument doc,
            List<Map<String, Object>> out, int depth) {
        if (depth > 50) return;
        if (obj instanceof com.itextpdf.kernel.pdf.PdfIndirectReference)
            obj = ((com.itextpdf.kernel.pdf.PdfIndirectReference) obj).getRefersTo(true);
        if (!(obj instanceof PdfDictionary)) return;
        PdfDictionary d = (PdfDictionary) obj;
        PdfName role = d.getAsName(PdfName.S);
        if (role != null) {
            String r = role.getValue();
            if (r.matches("H[1-6]")) {
                int level = Integer.parseInt(r.substring(1));
                PdfDictionary pgDict = d.getAsDictionary(PdfName.Pg);
                int pageNum = pgDict != null ? doc.getPageNumber(pgDict) : 0;
                String text = "";
                Set<Integer> mcids = new java.util.LinkedHashSet<>();
                collectMcids(d, mcids);
                if (!mcids.isEmpty() && pageNum > 0) {
                    try { text = extractTextForMcids(doc.getPage(pageNum), mcids); } catch (Exception ignored) {}
                }
                if (text.isEmpty()) {
                    com.itextpdf.kernel.pdf.PdfString at = d.getAsString(PdfName.ActualText);
                    if (at != null) text = at.toUnicodeString();
                }
                if (text.isEmpty()) {
                    com.itextpdf.kernel.pdf.PdfString alt = d.getAsString(PdfName.Alt);
                    if (alt != null) text = alt.toUnicodeString();
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("level", level);
                entry.put("page", pageNum);
                entry.put("text", text);
                out.add(entry);
            }
        }
        PdfObject k = d.get(PdfName.K);
        if (k instanceof com.itextpdf.kernel.pdf.PdfArray) {
            com.itextpdf.kernel.pdf.PdfArray arr = (com.itextpdf.kernel.pdf.PdfArray) k;
            for (int i = 0; i < arr.size(); i++) collectHeadingOutline(arr.get(i), doc, out, depth + 1);
        } else if (k instanceof PdfDictionary || k instanceof com.itextpdf.kernel.pdf.PdfIndirectReference) {
            collectHeadingOutline(k, doc, out, depth + 1);
        }
    }

    /** Collects all MCID integers from the K subtree of a struct element dict. */
    static void collectMcids(PdfObject obj, Set<Integer> mcids) {
        if (obj instanceof com.itextpdf.kernel.pdf.PdfIndirectReference)
            obj = ((com.itextpdf.kernel.pdf.PdfIndirectReference) obj).getRefersTo(true);
        if (obj instanceof PdfNumber) { mcids.add(((PdfNumber) obj).intValue()); return; }
        if (obj instanceof com.itextpdf.kernel.pdf.PdfArray) {
            com.itextpdf.kernel.pdf.PdfArray arr = (com.itextpdf.kernel.pdf.PdfArray) obj;
            for (int i = 0; i < arr.size(); i++) collectMcids(arr.get(i), mcids);
            return;
        }
        if (!(obj instanceof PdfDictionary)) return;
        PdfDictionary d = (PdfDictionary) obj;
        PdfNumber mcid = d.getAsNumber(PdfName.MCID);
        if (mcid != null) { mcids.add(mcid.intValue()); return; }
        PdfObject k = d.get(PdfName.K);
        if (k != null) collectMcids(k, mcids);
    }

    /** Extracts text from a page for the given set of MCIDs using PdfCanvasProcessor. */
    static String extractTextForMcids(com.itextpdf.kernel.pdf.PdfPage page, Set<Integer> targetMcids) {
        final StringBuilder collected = new StringBuilder();

        com.itextpdf.kernel.pdf.canvas.parser.PdfCanvasProcessor processor =
            new com.itextpdf.kernel.pdf.canvas.parser.PdfCanvasProcessor(
                new com.itextpdf.kernel.pdf.canvas.parser.listener.IEventListener() {
                    public void eventOccurred(
                            com.itextpdf.kernel.pdf.canvas.parser.data.IEventData data,
                            com.itextpdf.kernel.pdf.canvas.parser.EventType type) {
                        if (data instanceof com.itextpdf.kernel.pdf.canvas.parser.data.TextRenderInfo) {
                            com.itextpdf.kernel.pdf.canvas.parser.data.TextRenderInfo tri =
                                (com.itextpdf.kernel.pdf.canvas.parser.data.TextRenderInfo) data;
                            for (int mcid : targetMcids) {
                                if (tri.hasMcid(mcid)) {
                                    collected.append(tri.getText());
                                    break;
                                }
                            }
                        }
                    }
                    public Set<com.itextpdf.kernel.pdf.canvas.parser.EventType> getSupportedEvents() {
                        return Collections.singleton(com.itextpdf.kernel.pdf.canvas.parser.EventType.RENDER_TEXT);
                    }
                });

        try { processor.processPageContent(page); } catch (Exception ignored) {}
        return collected.toString().trim();
    }

    /** Counts occurrences of each tag type (H1, P, Table, Figure, etc.) in the struct tree. */
    static void collectTagTypeCounts(PdfObject obj, Map<String, Integer> counts, int depth) {
        if (depth > 100) return;
        if (obj instanceof com.itextpdf.kernel.pdf.PdfIndirectReference)
            obj = ((com.itextpdf.kernel.pdf.PdfIndirectReference) obj).getRefersTo(true);
        if (!(obj instanceof PdfDictionary)) return;
        PdfDictionary d = (PdfDictionary) obj;
        PdfName role = d.getAsName(PdfName.S);
        if (role != null) counts.merge(role.getValue(), 1, Integer::sum);
        PdfObject k = d.get(PdfName.K);
        if (k instanceof com.itextpdf.kernel.pdf.PdfArray) {
            com.itextpdf.kernel.pdf.PdfArray arr = (com.itextpdf.kernel.pdf.PdfArray) k;
            for (int i = 0; i < arr.size(); i++) collectTagTypeCounts(arr.get(i), counts, depth + 1);
        } else if (k instanceof PdfDictionary || k instanceof com.itextpdf.kernel.pdf.PdfIndirectReference) {
            collectTagTypeCounts(k, counts, depth + 1);
        }
    }
}
