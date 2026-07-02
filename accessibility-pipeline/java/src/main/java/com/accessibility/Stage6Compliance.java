package com.accessibility;

import com.itextpdf.io.source.ByteArrayOutputStream;
import com.itextpdf.kernel.pdf.PdfArray;
import com.itextpdf.kernel.pdf.PdfDictionary;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfIndirectReference;
import com.itextpdf.kernel.pdf.PdfName;
import com.itextpdf.kernel.pdf.PdfNumber;
import com.itextpdf.kernel.pdf.PdfObject;
import com.itextpdf.kernel.pdf.WriterProperties;
import com.itextpdf.kernel.pdf.PdfOutline;
import com.itextpdf.kernel.pdf.PdfPage;
import com.itextpdf.kernel.pdf.PdfReader;
import com.itextpdf.kernel.pdf.PdfResources;
import com.itextpdf.kernel.pdf.PdfStream;
import com.itextpdf.kernel.pdf.PdfString;
import com.itextpdf.kernel.pdf.PdfWriter;
import com.itextpdf.kernel.pdf.action.PdfAction;
import com.itextpdf.kernel.pdf.annot.PdfAnnotation;
import com.itextpdf.kernel.pdf.annot.PdfLinkAnnotation;
import com.itextpdf.kernel.pdf.navigation.PdfExplicitDestination;
import com.itextpdf.kernel.pdf.tagging.PdfObjRef;
import com.itextpdf.kernel.pdf.tagging.PdfStructElem;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.accessibility.PipelineModels.ComplianceCounts;
import com.accessibility.PipelineModels.HeadingEntry;
import com.accessibility.PipelineModels.PipelinePaths;

/**
 * Stage 6: PDF/UA compliance post-processing.
 * Fixes structural issues that block validators like PAC 2024 / veraPDF
 * and Adobe Acrobat's accessibility checker.
 */
class Stage6Compliance {

    private static final Set<String> ALT_ALLOWED_ROLES = new HashSet<>(
        Arrays.asList("Figure", "Formula", "Note"));

    static void stage6Compliance(PipelinePaths paths) throws IOException {
        System.out.println("\n[Stage 6] Compliance post-processing");
        Path src = Files.exists(paths.metadataPdf) ? paths.metadataPdf
                  : Files.exists(paths.altEnrichedPdf) ? paths.altEnrichedPdf
                  : Files.exists(paths.injectedPdf) ? paths.injectedPdf
                  : paths.inputPdf;

        ComplianceCounts c = new ComplianceCounts();
        try (PdfReader reader = new PdfReader(src.toString());
             PdfWriter writer = new PdfWriter(paths.finalPdf.toString(), new WriterProperties().setFullCompressionMode(false));
             PdfDocument doc  = new PdfDocument(reader, writer)) {

            if (!doc.isTagged() || doc.getStructTreeRoot() == null) {
                System.out.println("  No struct tree — skipping");
                return;
            }
            // [A] + [B]: walk struct tree, fix figures
            fixFigures(doc.getStructTreeRoot().getPdfObject(), false, c);
            // [H]: flatten "fake" tables
            fixTables(doc.getStructTreeRoot().getPdfObject(), c);
            // [C]: walk struct tree in reading order, demote out-of-sequence headings
            int[] lastLevel = {0};
            fixHeadings(doc.getStructTreeRoot().getPdfObject(), lastLevel, c);
            // [H2]: reorder struct tree top-level kids by page number
            Stage3Inject.reorderStructTreeByPage(doc, null);
            // [H4]: remove /Alt from inline/text elements
            stripAltFromInlineElements(doc.getStructTreeRoot().getPdfObject());
            // [H5]: for Figure elements that have /Alt, remove /ActualText from all descendants
            stripActualTextFromFigureDescendants(doc.getStructTreeRoot().getPdfObject());
            // [J]: wrap any content-stream rendering operations not inside BDC/EMC
            c.artifactPagesFixed = markUntaggedContentAsArtifact(doc);
            // [H3]: merge multiple Part elements for the same page
            c.mergedPages = Stage3Inject.mergeAndSortPageParts(doc);
            // [D]: build bookmarks after struct tree is in final reading order
            addBookmarks(doc, c);
            // [E]: set /Tabs /S on every page so Adobe Tab Order rule passes
            for (int i = 1; i <= doc.getNumberOfPages(); i++) {
                PdfDictionary pageDict = doc.getPage(i).getPdfObject();
                if (!PdfName.S.equals(pageDict.getAsName(PdfName.Tabs))) {
                    pageDict.put(PdfName.Tabs, PdfName.S);
                    c.tabsFixed++;
                }
            }
            // [F]: synthesize ToUnicode CMaps for WinAnsi fonts lacking them
            c.fontsEncodingFixed = synthesizeToUnicodeForWinAnsiFonts(doc);
            // [G]: drop an empty /AcroForm
            PdfObject af = doc.getCatalog().getPdfObject().get(PdfName.AcroForm);
            if (af instanceof PdfDictionary) {
                com.itextpdf.kernel.pdf.PdfArray fields =
                    ((PdfDictionary) af).getAsArray(PdfName.Fields);
                if (fields == null || fields.isEmpty()) {
                    doc.getCatalog().getPdfObject().remove(PdfName.AcroForm);
                    c.acroFormRemoved = true;
                }
            }
            // [I]: Tag link annotations
            c.annotationsTagged = tagLinkAnnotations(doc);
        }

        System.out.printf("  Nested figures -> NonStruct:     %d%n", c.nestedFigures);
        System.out.printf("  Decorative figures -> NonStruct: %d%n", c.decorativeFigures);
        System.out.printf("  Fake tables flattened:           %d%n", c.tablesFlattened);
        System.out.printf("  Headings demoted:                %d%n", c.headingsDemoted);
        System.out.printf("  Pages with merged Parts:         %d%n", c.mergedPages);
        System.out.printf("  Bookmarks added:                 %d%n", c.bookmarksAdded);
        System.out.printf("  Pages with /Tabs S fixed:        %d%n", c.tabsFixed);
        System.out.printf("  Fonts: ToUnicode CMaps added:    %d%n", c.fontsEncodingFixed);
        System.out.printf("  Empty AcroForm removed:          %s%n", c.acroFormRemoved ? "yes" : "no");
        System.out.printf("  Annotations tagged (/Link):      %d%n", c.annotationsTagged);
        System.out.printf("  Pages with untagged->Artifact:   %d%n", c.artifactPagesFixed);
        System.out.println("  Output: " + paths.finalPdf);
    }

    /**
     * [I] For every Link annotation in the document:
     *  1. Set /Contents to the link URI if no accessible name exists.
     *  2. Create a /Link struct element with an OBJR child.
     */
    static int tagLinkAnnotations(PdfDocument doc) {
        int tagged = 0;
        for (int pageNum = 1; pageNum <= doc.getNumberOfPages(); pageNum++) {
            PdfPage page = doc.getPage(pageNum);
            List<PdfAnnotation> annots = page.getAnnotations();
            for (PdfAnnotation annot : annots) {
                if (!(annot instanceof PdfLinkAnnotation)) continue;
                PdfDictionary annotDict = annot.getPdfObject();

                // 1. Ensure /Contents exists (accessible name for the link)
                if (!annotDict.containsKey(PdfName.Contents)) {
                    String uri = extractLinkUri(annotDict);
                    if (uri != null && !uri.isBlank()) {
                        annotDict.put(PdfName.Contents, new PdfString(uri));
                    }
                }

                // 2. Add to struct tree unless already registered
                try {
                    int nextIdx = doc.getStructTreeRoot().getParentTreeNextKey();

                    PdfStructElem linkElem = new PdfStructElem(doc, PdfName.Link);
                    linkElem.getPdfObject().put(PdfName.Pg,
                        page.getPdfObject().getIndirectReference());

                    doc.getStructTreeRoot().addKid(linkElem);

                    PdfObjRef objRef = new PdfObjRef(annot, linkElem, nextIdx);
                    linkElem.addKid(objRef);

                    tagged++;
                } catch (Exception e) {
                    System.err.println("  [warn] could not tag link annotation on page "
                        + pageNum + ": " + e.getMessage());
                }
            }
        }
        return tagged;
    }

    /** Extract the URI string from a Link annotation's /A action dict. */
    static String extractLinkUri(PdfDictionary annotDict) {
        PdfDictionary action = annotDict.getAsDictionary(PdfName.A);
        if (action == null) return null;
        PdfString uri = action.getAsString(PdfName.URI);
        return uri != null ? uri.toUnicodeString() : null;
    }

    /**
     * [F] Walk every Font dictionary in the doc and synthesize a ToUnicode
     * CMap for fonts that lack one AND use /WinAnsiEncoding (or no encoding).
     */
    static int synthesizeToUnicodeForWinAnsiFonts(PdfDocument doc) {
        int fixed = 0;
        Set<com.itextpdf.kernel.pdf.PdfIndirectReference> seen = new HashSet<>();
        for (int i = 1; i <= doc.getNumberOfPages(); i++) {
            PdfDictionary resources = doc.getPage(i).getResources().getPdfObject();
            PdfDictionary fonts = resources.getAsDictionary(PdfName.Font);
            if (fonts == null) continue;
            for (PdfName key : new ArrayList<>(fonts.keySet())) {
                PdfObject raw = fonts.get(key, true);
                if (!(raw instanceof PdfDictionary)) continue;
                PdfDictionary fd = (PdfDictionary) raw;
                com.itextpdf.kernel.pdf.PdfIndirectReference ref = fd.getIndirectReference();
                if (ref != null && !seen.add(ref)) continue;
                if (fd.containsKey(PdfName.ToUnicode)) continue;

                PdfName subtype = fd.getAsName(PdfName.Subtype);
                if (subtype != null && "Type0".equals(subtype.getValue())) continue;
                PdfObject enc = fd.get(PdfName.Encoding);
                boolean okEnc = false;
                if (enc == null) {
                    okEnc = true;
                } else if (enc instanceof PdfName) {
                    String n = ((PdfName) enc).getValue();
                    okEnc = "WinAnsiEncoding".equals(n) || "MacRomanEncoding".equals(n);
                } else if (enc instanceof PdfDictionary) {
                    PdfDictionary encDict = (PdfDictionary) enc;
                    com.itextpdf.kernel.pdf.PdfArray diffs = encDict.getAsArray(PdfName.Differences);
                    if (diffs != null) {
                        PdfName base = encDict.getAsName(PdfName.BaseEncoding);
                        int[] charMap = "MacRomanEncoding".equals(base != null ? base.getValue() : "")
                            ? macRomanUnicodeTable() : winAnsiUnicodeTable();
                        applyDifferences(charMap, diffs);
                        PdfStream cmap = buildCustomToUnicodeCMap(charMap);
                        cmap.makeIndirect(doc);
                        fd.put(PdfName.ToUnicode, cmap);
                        fixed++;
                        continue;
                    }
                    if (!encDict.containsKey(PdfName.Differences)) {
                        PdfName base = encDict.getAsName(PdfName.BaseEncoding);
                        okEnc = base == null
                            || "WinAnsiEncoding".equals(base.getValue())
                            || "MacRomanEncoding".equals(base.getValue());
                    }
                }
                if (!okEnc) continue;

                PdfStream cmap = buildWinAnsiToUnicodeCMap();
                cmap.makeIndirect(doc);
                fd.put(PdfName.ToUnicode, cmap);
                fixed++;
            }
        }
        return fixed;
    }

    /** Generate a ToUnicode CMap stream that maps WinAnsi byte codes to Unicode. */
    static PdfStream buildWinAnsiToUnicodeCMap() {
        int[] m = winAnsiUnicodeTable();
        StringBuilder sb = new StringBuilder(8192);
        sb.append("/CIDInit /ProcSet findresource begin\n");
        sb.append("12 dict begin\nbegincmap\n");
        sb.append("/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n");
        sb.append("/CMapName /Adobe-Identity-UCS def\n");
        sb.append("/CMapType 2 def\n");
        sb.append("1 begincodespacerange\n<00> <FF>\nendcodespacerange\n");
        for (int start = 0; start < 256; start += 100) {
            int end = Math.min(start + 100, 256);
            sb.append(end - start).append(" beginbfchar\n");
            for (int c = start; c < end; c++) {
                sb.append(String.format(Locale.ROOT, "<%02X> <%04X>%n", c, m[c]));
            }
            sb.append("endbfchar\n");
        }
        sb.append("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n");
        return new PdfStream(sb.toString().getBytes(StandardCharsets.US_ASCII));
    }

    /** WinAnsi (Windows-1252) byte -> Unicode code-point table. */
    static int[] winAnsiUnicodeTable() {
        int[] m = new int[256];
        for (int i = 0; i < 256; i++) m[i] = i;
        m[0x80] = 0x20AC; m[0x82] = 0x201A; m[0x83] = 0x0192; m[0x84] = 0x201E;
        m[0x85] = 0x2026; m[0x86] = 0x2020; m[0x87] = 0x2021; m[0x88] = 0x02C6;
        m[0x89] = 0x2030; m[0x8A] = 0x0160; m[0x8B] = 0x2039; m[0x8C] = 0x0152;
        m[0x8E] = 0x017D;
        m[0x91] = 0x2018; m[0x92] = 0x2019; m[0x93] = 0x201C; m[0x94] = 0x201D;
        m[0x95] = 0x2022; m[0x96] = 0x2013; m[0x97] = 0x2014; m[0x98] = 0x02DC;
        m[0x99] = 0x2122; m[0x9A] = 0x0161; m[0x9B] = 0x203A; m[0x9C] = 0x0153;
        m[0x9E] = 0x017E; m[0x9F] = 0x0178;
        m[0x81] = 0xFFFD; m[0x8D] = 0xFFFD; m[0x8F] = 0xFFFD;
        m[0x90] = 0xFFFD; m[0x9D] = 0xFFFD;
        return m;
    }

    /** Mac Roman byte -> Unicode code-point table. */
    static int[] macRomanUnicodeTable() {
        int[] m = new int[256];
        for (int i = 0; i < 128; i++) m[i] = i;
        int[] hi = {
            0x00C4,0x00C5,0x00C7,0x00C9,0x00D1,0x00D6,0x00DC,0x00E1,0x00E0,0x00E2,0x00E4,0x00E5,0x00E7,0x00E9,0x00E8,0x00EA,
            0x00EB,0x00ED,0x00EC,0x00EE,0x00EF,0x00F1,0x00F3,0x00F2,0x00F4,0x00F6,0x00FA,0x00F9,0x00FB,0x00FC,0x2020,0x00B0,
            0x00A2,0x00A3,0x00A7,0x2022,0x00B6,0x00DF,0x00AE,0x00A9,0x2122,0x00B4,0x00A8,0x2260,0x00C6,0x00D8,0x221E,0x00B1,
            0x2264,0x2265,0x00A5,0x00B5,0x2202,0x2211,0x220F,0x03C0,0x222B,0x00AA,0x00BA,0x03A9,0x00E6,0x00F8,0x00BF,0x00A1,
            0x00AC,0x221A,0x0192,0x2248,0x2206,0x00AB,0x00BB,0x2026,0x00A0,0x00C0,0x00C3,0x00D5,0x0152,0x0153,0x2013,0x2014,
            0x201C,0x201D,0x2018,0x2019,0x00F7,0x25CA,0x00FF,0x0178,0x2044,0x20AC,0x2039,0x203A,0xFB01,0xFB02,0x2021,0x00B7,
            0x201A,0x201E,0x2030,0x00C2,0x00CA,0x00C1,0x00CB,0x00C8,0x00CD,0x00CE,0x00CF,0x00CC,0x00D3,0x00D4,0xF8FF,0x00D2,
            0x00DA,0x00DB,0x00D9,0x0131,0x02C6,0x02DC,0x00AF,0x02D8,0x02D9,0x02DA,0x00B8,0x02DD,0x02DB,0x02C7,0xFFFD,0xFFFD
        };
        for (int i = 0; i < 128; i++) m[0x80 + i] = hi[i];
        return m;
    }

    /** Apply a PDF /Differences array on top of an existing byte->Unicode table. */
    static void applyDifferences(int[] charMap, com.itextpdf.kernel.pdf.PdfArray diffs) {
        int code = 0;
        for (com.itextpdf.kernel.pdf.PdfObject obj : diffs) {
            if (obj instanceof PdfNumber) {
                code = ((PdfNumber) obj).intValue();
            } else if (obj instanceof PdfName) {
                int u = glyphNameToUnicode(((PdfName) obj).getValue());
                if (code >= 0 && code < 256) charMap[code] = u;
                code++;
            }
        }
    }

    /** Map a PDF glyph name to a Unicode code point. */
    static int glyphNameToUnicode(String name) {
        if (name.startsWith("uni") && name.length() >= 7) {
            try { return Integer.parseInt(name.substring(3, 7), 16); } catch (NumberFormatException ignored) {}
        }
        if (name.startsWith("u") && name.length() >= 5 && name.length() <= 7) {
            try { int v = Integer.parseInt(name.substring(1), 16); if (v > 0) return v; } catch (NumberFormatException ignored) {}
        }
        if (name.startsWith("parenleft"))       return 0x0028;
        if (name.startsWith("parenright"))      return 0x0029;
        if (name.startsWith("bracketleft"))     return 0x005B;
        if (name.startsWith("bracketright"))    return 0x005D;
        if (name.startsWith("braceleft"))       return 0x007B;
        if (name.startsWith("braceright"))      return 0x007D;
        if (name.startsWith("angbracketleft"))  return 0x27E8;
        if (name.startsWith("angbracketright")) return 0x27E9;
        if (name.startsWith("vextend") || name.equals("vextendsingle")) return 0x007C;
        Integer u = GLYPH_LIST.get(name);
        return u != null ? u : 0xFFFD;
    }

    /** Build a ToUnicode CMap stream from an arbitrary 256-entry byte->Unicode table. */
    static PdfStream buildCustomToUnicodeCMap(int[] charMap) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n");
        sb.append("/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n");
        sb.append("/CMapName /Adobe-Identity-UCS def\n/CMapType 2 def\n");
        sb.append("1 begincodespacerange\n<00> <FF>\nendcodespacerange\n");
        for (int start = 0; start < 256; start += 100) {
            int end = Math.min(start + 100, 256);
            sb.append(end - start).append(" beginbfchar\n");
            for (int c = start; c < end; c++) {
                int cp = charMap[c];
                if (cp > 0xFFFF) {
                    int hi = 0xD800 + ((cp - 0x10000) >> 10);
                    int lo = 0xDC00 + ((cp - 0x10000) & 0x3FF);
                    sb.append(String.format(Locale.ROOT, "<%02X> <%04X%04X>%n", c, hi, lo));
                } else {
                    sb.append(String.format(Locale.ROOT, "<%02X> <%04X>%n", c, cp));
                }
            }
            sb.append("endbfchar\n");
        }
        sb.append("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n");
        return new PdfStream(sb.toString().getBytes(StandardCharsets.US_ASCII));
    }

    /** Adobe Glyph List (focused on Latin, Greek, math, and scientific PDF content). */
    private static final Map<String, Integer> GLYPH_LIST = buildGlyphList();
    private static Map<String, Integer> buildGlyphList() {
        Map<String, Integer> m = new HashMap<>(512);
        // Standard ASCII
        m.put("space",0x0020); m.put("exclam",0x0021); m.put("quotedbl",0x0022); m.put("numbersign",0x0023);
        m.put("dollar",0x0024); m.put("percent",0x0025); m.put("ampersand",0x0026); m.put("quotesingle",0x0027);
        m.put("parenleft",0x0028); m.put("parenright",0x0029); m.put("asterisk",0x002A); m.put("plus",0x002B);
        m.put("comma",0x002C); m.put("hyphen",0x002D); m.put("period",0x002E); m.put("slash",0x002F);
        m.put("colon",0x003A); m.put("semicolon",0x003B); m.put("less",0x003C); m.put("equal",0x003D);
        m.put("greater",0x003E); m.put("question",0x003F); m.put("at",0x0040);
        m.put("bracketleft",0x005B); m.put("backslash",0x005C); m.put("bracketright",0x005D);
        m.put("asciicircum",0x005E); m.put("underscore",0x005F); m.put("grave",0x0060);
        m.put("braceleft",0x007B); m.put("bar",0x007C); m.put("braceright",0x007D); m.put("asciitilde",0x007E);
        // A-Z, a-z
        String abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
        for (int i = 0; i < abc.length(); i++) m.put(String.valueOf(abc.charAt(i)), (int) abc.charAt(i));
        // 0-9
        for (int i = 0; i <= 9; i++) m.put(new String[]{"zero","one","two","three","four","five","six","seven","eight","nine"}[i], 0x30+i);
        // Greek uppercase
        m.put("Alpha",0x0391); m.put("Beta",0x0392); m.put("Gamma",0x0393); m.put("Delta",0x0394);
        m.put("Epsilon",0x0395); m.put("Zeta",0x0396); m.put("Eta",0x0397); m.put("Theta",0x0398);
        m.put("Iota",0x0399); m.put("Kappa",0x039A); m.put("Lambda",0x039B); m.put("Mu",0x039C);
        m.put("Nu",0x039D); m.put("Xi",0x039E); m.put("Omicron",0x039F); m.put("Pi",0x03A0);
        m.put("Rho",0x03A1); m.put("Sigma",0x03A3); m.put("Tau",0x03A4); m.put("Upsilon",0x03A5);
        m.put("Phi",0x03A6); m.put("Chi",0x03A7); m.put("Psi",0x03A8); m.put("Omega",0x03A9);
        // Greek lowercase
        m.put("alpha",0x03B1); m.put("beta",0x03B2); m.put("gamma",0x03B3); m.put("delta",0x03B4);
        m.put("epsilon",0x03B5); m.put("zeta",0x03B6); m.put("eta",0x03B7); m.put("theta",0x03B8);
        m.put("iota",0x03B9); m.put("kappa",0x03BA); m.put("lambda",0x03BB); m.put("mu",0x03BC);
        m.put("nu",0x03BD); m.put("xi",0x03BE); m.put("omicron",0x03BF); m.put("pi",0x03C0);
        m.put("rho",0x03C1); m.put("sigma",0x03C3); m.put("tau",0x03C4); m.put("upsilon",0x03C5);
        m.put("phi",0x03C6); m.put("chi",0x03C7); m.put("psi",0x03C8); m.put("omega",0x03C9);
        // Greek variants (TeX names)
        m.put("epsilon1",0x03F5); m.put("theta1",0x03D1); m.put("phi1",0x03D5);
        m.put("omega1",0x03D6); m.put("sigma1",0x03C2); m.put("kappa1",0x03D0);
        m.put("rho1",0x03F1); m.put("Upsilon1",0x03D2); m.put("varsigma",0x03C2);
        // Math operators
        m.put("minus",0x2212); m.put("plusminus",0x00B1); m.put("minusplus",0x2213);
        m.put("multiply",0x00D7); m.put("divide",0x00F7); m.put("periodcentered",0x00B7);
        m.put("dotmath",0x22C5); m.put("cdot",0x22C5); m.put("star",0x22C6);
        m.put("circleplus",0x2295); m.put("circleminus",0x2296); m.put("circlemultiply",0x2297);
        m.put("circledivide",0x2298); m.put("circ",0x2218); m.put("bullet",0x2022);
        m.put("approxequal",0x2248); m.put("notequal",0x2260); m.put("lessequal",0x2264);
        m.put("greaterequal",0x2265); m.put("equivalence",0x2261); m.put("similar",0x223C);
        m.put("congruent",0x2245); m.put("simequal",0x2243); m.put("asym",0x224D);
        m.put("proportional",0x221D); m.put("propto",0x221D); m.put("lessmuch",0x226A);
        m.put("greatermuch",0x226B); m.put("logicalnot",0x00AC); m.put("logicaland",0x2227);
        m.put("logicalor",0x2228); m.put("therefore",0x2234); m.put("because",0x2235);
        m.put("perpendicular",0x22A5); m.put("top",0x22A4); m.put("parallel",0x2225);
        m.put("angle",0x2220); m.put("vdash",0x22A2); m.put("dashv",0x22A3); m.put("models",0x22A8);
        m.put("lhd",0x22B2); m.put("rhd",0x22B3); m.put("unlhd",0x22B4); m.put("unrhd",0x22B5);
        m.put("bowtie",0x22C8); m.put("sqcap",0x2293); m.put("sqcup",0x2294);
        m.put("cap",0x2229); m.put("cup",0x222A); m.put("vee",0x2228); m.put("wedge",0x2227);
        // Calculus & analysis
        m.put("partialdiff",0x2202); m.put("nabla",0x2207); m.put("infinity",0x221E);
        m.put("integral",0x222B); m.put("summation",0x2211); m.put("product",0x220F);
        m.put("radical",0x221A); m.put("surd",0x221A); m.put("degree",0x00B0);
        // Set theory
        m.put("element",0x2208); m.put("notelement",0x2209); m.put("suchthat",0x220B);
        m.put("propersubset",0x2282); m.put("propersuperset",0x2283);
        m.put("subset",0x2286); m.put("superset",0x2287);
        m.put("intersection",0x2229); m.put("union",0x222A);
        m.put("emptyset",0x2205); m.put("forall",0x2200); m.put("exists",0x2203);
        // Special symbols
        m.put("aleph",0x2135); m.put("hbar",0x210F); m.put("planckover2pi",0x210F);
        m.put("ell",0x2113); m.put("Ifraktur",0x2111); m.put("Rfraktur",0x211C);
        m.put("weierstrass",0x2118); m.put("angstrom",0x212B);
        m.put("prime",0x2032); m.put("doubleprime",0x2033); m.put("tripleprime",0x2034);
        m.put("negationslash",0x0338);
        // Arrows
        m.put("arrowleft",0x2190); m.put("arrowup",0x2191); m.put("arrowright",0x2192);
        m.put("arrowdown",0x2193); m.put("arrowboth",0x2194); m.put("arrowupdn",0x2195);
        m.put("arrowdblleft",0x21D0); m.put("arrowdblup",0x21D1); m.put("arrowdblright",0x21D2);
        m.put("arrowdbldown",0x21D3); m.put("arrowdblboth",0x21D4);
        m.put("mapsto",0x21A6); m.put("hookrightarrow",0x21AA); m.put("hookleftarrow",0x21A9);
        m.put("nearrow",0x2197); m.put("searrow",0x2198); m.put("nwarrow",0x2196); m.put("swarrow",0x2199);
        m.put("rightharpoonup",0x21C0); m.put("leftharpoonup",0x21BC);
        m.put("rightharpoondown",0x21C1); m.put("leftharpoondown",0x21BD);
        m.put("rightleftharpoons",0x21CC);
        // Typographic
        m.put("ellipsis",0x2026); m.put("endash",0x2013); m.put("emdash",0x2014);
        m.put("quoteright",0x2019); m.put("quoteleft",0x2018);
        m.put("quotedblright",0x201D); m.put("quotedblleft",0x201C);
        m.put("quotedblbase",0x201E); m.put("quotesinglbase",0x201A);
        m.put("dagger",0x2020); m.put("daggerdbl",0x2021); m.put("perthousand",0x2030);
        m.put("copyright",0x00A9); m.put("registered",0x00AE); m.put("trademark",0x2122);
        m.put("section",0x00A7); m.put("paragraph",0x00B6);
        m.put("guillemotleft",0x00AB); m.put("guillemotright",0x00BB);
        m.put("guilsinglleft",0x2039); m.put("guilsinglright",0x203A);
        m.put("fi",0xFB01); m.put("fl",0xFB02); m.put("ff",0xFB00); m.put("ffi",0xFB03); m.put("ffl",0xFB04);
        // Diacritics
        m.put("dotaccent",0x02D9); m.put("hungarumlaut",0x02DD); m.put("ogonek",0x02DB);
        m.put("caron",0x02C7); m.put("breve",0x02D8); m.put("ring",0x02DA);
        m.put("tilde",0x02DC); m.put("circumflex",0x02C6); m.put("macron",0x00AF);
        m.put("cedilla",0x00B8); m.put("dieresis",0x00A8); m.put("acute",0x00B4);
        m.put("dotlessi",0x0131); m.put("dotlessj",0x0237);
        // Accented Latin uppercase
        m.put("Aacute",0x00C1); m.put("Agrave",0x00C0); m.put("Acircumflex",0x00C2); m.put("Atilde",0x00C3);
        m.put("Adieresis",0x00C4); m.put("Aring",0x00C5); m.put("AE",0x00C6); m.put("Ccedilla",0x00C7);
        m.put("Eacute",0x00C9); m.put("Egrave",0x00C8); m.put("Ecircumflex",0x00CA); m.put("Edieresis",0x00CB);
        m.put("Iacute",0x00CD); m.put("Igrave",0x00CC); m.put("Icircumflex",0x00CE); m.put("Idieresis",0x00CF);
        m.put("Eth",0x00D0); m.put("Ntilde",0x00D1); m.put("Oacute",0x00D3); m.put("Ograve",0x00D2);
        m.put("Ocircumflex",0x00D4); m.put("Otilde",0x00D5); m.put("Odieresis",0x00D6);
        m.put("Oslash",0x00D8); m.put("Uacute",0x00DA); m.put("Ugrave",0x00D9);
        m.put("Ucircumflex",0x00DB); m.put("Udieresis",0x00DC); m.put("Yacute",0x00DD);
        m.put("Thorn",0x00DE); m.put("germandbls",0x00DF);
        m.put("Lslash",0x0141); m.put("OE",0x0152); m.put("Scaron",0x0160); m.put("Zcaron",0x017D);
        // Accented Latin lowercase
        m.put("aacute",0x00E1); m.put("agrave",0x00E0); m.put("acircumflex",0x00E2); m.put("atilde",0x00E3);
        m.put("adieresis",0x00E4); m.put("aring",0x00E5); m.put("ae",0x00E6); m.put("ccedilla",0x00E7);
        m.put("eacute",0x00E9); m.put("egrave",0x00E8); m.put("ecircumflex",0x00EA); m.put("edieresis",0x00EB);
        m.put("iacute",0x00ED); m.put("igrave",0x00EC); m.put("icircumflex",0x00EE); m.put("idieresis",0x00EF);
        m.put("eth",0x00F0); m.put("ntilde",0x00F1); m.put("oacute",0x00F3); m.put("ograve",0x00F2);
        m.put("ocircumflex",0x00F4); m.put("otilde",0x00F5); m.put("odieresis",0x00F6);
        m.put("oslash",0x00F8); m.put("uacute",0x00FA); m.put("ugrave",0x00F9);
        m.put("ucircumflex",0x00FB); m.put("udieresis",0x00FC); m.put("yacute",0x00FD);
        m.put("thorn",0x00FE); m.put("ydieresis",0x00FF);
        m.put("lslash",0x0142); m.put("oe",0x0153); m.put("scaron",0x0161); m.put("zcaron",0x017E);
        m.put("florin",0x0192);
        // Currency & misc
        m.put("cent",0x00A2); m.put("sterling",0x00A3); m.put("currency",0x00A4);
        m.put("yen",0x00A5); m.put("Euro",0x20AC); m.put("euro",0x20AC);
        m.put("fraction",0x2044); m.put("onequarter",0x00BC); m.put("onehalf",0x00BD);
        m.put("threequarters",0x00BE); m.put("onesuperior",0x00B9); m.put("twosuperior",0x00B2);
        m.put("threesuperior",0x00B3); m.put("ordfeminine",0x00AA); m.put("ordmasculine",0x00BA);
        // Geometric / misc math
        m.put("square",0x25A1); m.put("blacksquare",0x25A0); m.put("diamond",0x22C4);
        m.put("lozenge",0x25CA); m.put("triangleup",0x25B3); m.put("triangledown",0x25BD);
        m.put("triangleright",0x25B7); m.put("triangleleft",0x25C1);
        m.put("flat",0x266D); m.put("natural",0x266E); m.put("sharp",0x266F);
        m.put("clubsuit",0x2663); m.put("diamondsuit",0x2662); m.put("heartsuit",0x2661); m.put("spadesuit",0x2660);
        return m;
    }

    /**
     * [D] Build a PDF outline (bookmarks) from H1-H6 entries in reading order.
     */
    static void addBookmarks(PdfDocument doc, ComplianceCounts c) {
        if (doc.getStructTreeRoot() == null) return;

        Map<com.itextpdf.kernel.pdf.PdfIndirectReference, Integer> pageToNum = new HashMap<>();
        for (int i = 1; i <= doc.getNumberOfPages(); i++) {
            pageToNum.put(doc.getPage(i).getPdfObject().getIndirectReference(), i);
        }

        Map<Integer, Map<Integer, String>> mcidTextByPage = new HashMap<>();
        List<HeadingEntry> headings = new ArrayList<>();
        collectHeadings(doc.getStructTreeRoot().getPdfObject(), null, pageToNum, mcidTextByPage, doc, headings);
        if (headings.isEmpty()) return;

        doc.getCatalog().remove(PdfName.Outlines);
        doc.initializeOutlines();
        PdfOutline root = doc.getOutlines(false);

        java.util.Deque<int[]> levelStack = new java.util.ArrayDeque<>();
        java.util.Deque<PdfOutline> nodeStack = new java.util.ArrayDeque<>();
        nodeStack.push(root);
        levelStack.push(new int[]{0});

        for (HeadingEntry h : headings) {
            while (levelStack.peek()[0] >= h.level && nodeStack.size() > 1) {
                nodeStack.pop();
                levelStack.pop();
            }
            String label = h.text == null || h.text.isBlank()
                ? ("Heading on page " + h.page)
                : (h.text.length() > 120 ? h.text.substring(0, 120) : h.text);
            PdfOutline child = nodeStack.peek().addOutline(label);
            child.addDestination(PdfExplicitDestination.createFit(doc.getPage(h.page)));
            nodeStack.push(child);
            levelStack.push(new int[]{h.level});
            c.bookmarksAdded++;
        }
    }

    /** Walk the struct tree, collecting H1-H6 with page and text. */
    static void collectHeadings(PdfObject node, Integer inheritedPage,
            Map<com.itextpdf.kernel.pdf.PdfIndirectReference, Integer> pageToNum,
            Map<Integer, Map<Integer, String>> mcidTextByPage,
            PdfDocument doc, List<HeadingEntry> out) {
        if (!(node instanceof PdfDictionary)) return;
        PdfDictionary n = (PdfDictionary) node;
        Integer curPage = inheritedPage;
        PdfObject pg = n.get(PdfName.Pg);
        if (pg != null && pg.getIndirectReference() != null) {
            Integer pn = pageToNum.get(pg.getIndirectReference());
            if (pn != null) curPage = pn;
        }
        PdfName role = n.getAsName(PdfName.S);
        if (role != null) {
            String s = role.getValue();
            if (s != null && s.length() == 2 && s.charAt(0) == 'H' && Character.isDigit(s.charAt(1)) && curPage != null) {
                int lvl = s.charAt(1) - '0';
                List<Integer> mcids = new ArrayList<>();
                Stage4AltText.collectMcidsInSubtree(n, mcids);
                Map<Integer, String> pageText = mcidTextByPage.computeIfAbsent(curPage, p -> {
                    try { return buildMcidTextMap(doc.getPage(p)); }
                    catch (IOException e) { return Collections.emptyMap(); }
                });
                StringBuilder sb = new StringBuilder();
                for (int m : mcids) {
                    String t = pageText.get(m);
                    if (t != null && !t.isBlank()) {
                        if (sb.length() > 0) sb.append(' ');
                        sb.append(t);
                    }
                }
                out.add(new HeadingEntry(curPage, lvl, sb.toString().trim()));
            }
        }
        PdfObject k = n.get(PdfName.K);
        if (k instanceof com.itextpdf.kernel.pdf.PdfArray) {
            for (PdfObject kk : (com.itextpdf.kernel.pdf.PdfArray) k) {
                if (kk instanceof PdfDictionary) collectHeadings(kk, curPage, pageToNum, mcidTextByPage, doc, out);
            }
        } else if (k instanceof PdfDictionary) {
            collectHeadings(k, curPage, pageToNum, mcidTextByPage, doc, out);
        }
    }

    /** Build {mcid: text} for one page by walking its content stream. */
    static Map<Integer, String> buildMcidTextMap(PdfPage page) throws IOException {
        byte[] bytes = page.getContentBytes();
        Map<Integer, String> result = new HashMap<>();
        if (bytes == null || bytes.length == 0) return result;
        List<List<PdfObject>> ops = ContentStreamWalker.parseOperators(bytes, ContentStreamWalker.safePageResources(page));
        java.util.Deque<Integer> tagStack = new java.util.ArrayDeque<>();
        Map<Integer, StringBuilder> buffers = new HashMap<>();
        for (List<PdfObject> op : ops) {
            String name = ((com.itextpdf.kernel.pdf.PdfLiteral) op.get(op.size() - 1)).toString();
            int sz = op.size() - 1;
            if ("BDC".equals(name)) {
                Integer mcid = null;
                if (sz >= 2 && op.get(1) instanceof PdfDictionary) {
                    PdfNumber mc = ((PdfDictionary) op.get(1)).getAsNumber(PdfName.MCID);
                    if (mc != null) mcid = mc.intValue();
                }
                tagStack.push(mcid == null ? -1 : mcid);
            } else if ("BMC".equals(name)) {
                tagStack.push(-1);
            } else if ("EMC".equals(name)) {
                if (!tagStack.isEmpty()) tagStack.pop();
            } else if ("Tj".equals(name) || "TJ".equals(name) || "'".equals(name) || "\"".equals(name)) {
                Integer top = tagStack.peek();
                if (top != null && top >= 0) {
                    StringBuilder sb = buffers.computeIfAbsent(top, k -> new StringBuilder());
                    for (int i = 0; i < sz; i++) {
                        PdfObject o = op.get(i);
                        if (o instanceof PdfString) sb.append(((PdfString) o).toUnicodeString());
                        else if (o instanceof com.itextpdf.kernel.pdf.PdfArray) {
                            for (PdfObject inner : (com.itextpdf.kernel.pdf.PdfArray) o) {
                                if (inner instanceof PdfString) sb.append(((PdfString) inner).toUnicodeString());
                            }
                        }
                    }
                }
            }
        }
        for (Map.Entry<Integer, StringBuilder> e : buffers.entrySet()) {
            result.put(e.getKey(), e.getValue().toString().trim());
        }
        return result;
    }

    /**
     * [A] inner /Figure -> /NonStruct.
     * [B] /Figure with missing or empty /Alt -> /NonStruct.
     */
    static void fixFigures(PdfObject node, boolean parentIsFigure, ComplianceCounts c) {
        if (!(node instanceof PdfDictionary)) return;
        PdfDictionary n = (PdfDictionary) node;
        PdfName role = n.getAsName(PdfName.S);
        boolean isFigure = PdfName.Figure.equals(role);

        if (isFigure) {
            if (parentIsFigure) {
                n.put(PdfName.S, PdfName.NonStruct);
                n.remove(PdfName.Alt);
                c.nestedFigures++;
                isFigure = false;
            } else {
                PdfString alt = n.getAsString(PdfName.Alt);
                boolean hasUsefulAlt = alt != null && !alt.toUnicodeString().isBlank();
                if (!hasUsefulAlt) {
                    n.put(PdfName.S, PdfName.NonStruct);
                    n.remove(PdfName.Alt);
                    c.decorativeFigures++;
                    isFigure = false;
                }
            }
        }

        PdfObject k = n.get(PdfName.K);
        if (k instanceof com.itextpdf.kernel.pdf.PdfArray) {
            for (PdfObject kk : (com.itextpdf.kernel.pdf.PdfArray) k) {
                if (kk instanceof PdfDictionary) fixFigures(kk, isFigure, c);
            }
        } else if (k instanceof PdfDictionary) {
            fixFigures(k, isFigure, c);
        }
    }

    /**
     * For every Figure struct element that has /Alt, remove /ActualText from all
     * of its descendants.
     */
    static void stripActualTextFromFigureDescendants(PdfObject node) {
        if (node instanceof PdfIndirectReference)
            node = ((PdfIndirectReference) node).getRefersTo(true);
        if (!(node instanceof PdfDictionary)) return;
        PdfDictionary n = (PdfDictionary) node;
        PdfName role = n.getAsName(PdfName.S);
        boolean isFigureWithAlt = PdfName.Figure.equals(role) && n.containsKey(PdfName.Alt);
        if (isFigureWithAlt) {
            stripActualTextRecursive(n);
            return;
        }
        PdfObject k = n.get(PdfName.K);
        if (k instanceof PdfIndirectReference)
            k = ((PdfIndirectReference) k).getRefersTo(true);
        if (k instanceof PdfArray) {
            for (PdfObject kid : (PdfArray) k) {
                if (kid instanceof PdfIndirectReference)
                    kid = ((PdfIndirectReference) kid).getRefersTo(true);
                if (kid instanceof PdfDictionary) stripActualTextFromFigureDescendants(kid);
            }
        } else if (k instanceof PdfDictionary) {
            stripActualTextFromFigureDescendants(k);
        }
    }

    private static void stripActualTextRecursive(PdfDictionary node) {
        if (node == null) return;
        PdfObject k = node.get(PdfName.K);
        if (k instanceof PdfIndirectReference)
            k = ((PdfIndirectReference) k).getRefersTo(true);
        if (k instanceof PdfArray) {
            for (PdfObject kid : (PdfArray) k) {
                if (kid instanceof PdfIndirectReference)
                    kid = ((PdfIndirectReference) kid).getRefersTo(true);
                if (kid instanceof PdfDictionary) {
                    ((PdfDictionary) kid).remove(PdfName.ActualText);
                    stripActualTextRecursive((PdfDictionary) kid);
                }
            }
        } else if (k instanceof PdfDictionary) {
            ((PdfDictionary) k).remove(PdfName.ActualText);
            stripActualTextRecursive((PdfDictionary) k);
        }
    }

    /** Remove /Alt from any struct element whose role is not Figure, Formula, or Note. */
    static void stripAltFromInlineElements(PdfObject node) {
        if (node instanceof PdfIndirectReference)
            node = ((PdfIndirectReference) node).getRefersTo(true);
        if (!(node instanceof PdfDictionary)) return;
        PdfDictionary n = (PdfDictionary) node;
        PdfName role = n.getAsName(PdfName.S);
        if (role != null && !ALT_ALLOWED_ROLES.contains(role.getValue())) {
            n.remove(PdfName.Alt);
        }
        PdfObject k = n.get(PdfName.K);
        if (k instanceof PdfIndirectReference)
            k = ((PdfIndirectReference) k).getRefersTo(true);
        if (k instanceof PdfArray) {
            for (PdfObject kid : (PdfArray) k) {
                if (kid instanceof PdfIndirectReference)
                    kid = ((PdfIndirectReference) kid).getRefersTo(true);
                if (kid instanceof PdfDictionary) stripAltFromInlineElements(kid);
            }
        } else if (k instanceof PdfDictionary) {
            stripAltFromInlineElements(k);
        }
    }

    /**
     * [J] Scan every page's content stream and wrap any rendering operations
     * that are NOT inside a BDC/EMC pair with "/Artifact BMC...EMC" markers.
     */
    static int markUntaggedContentAsArtifact(PdfDocument doc) throws IOException {
        Set<String> RENDERING = new HashSet<>(Arrays.asList(
            "f", "F", "f*", "S", "s", "B", "B*", "b", "b*",
            "Tj", "TJ", "'", "\"", "Do", "EI"
        ));
        int pagesFixed = 0;
        for (int pageNum = 1; pageNum <= doc.getNumberOfPages(); pageNum++) {
            PdfPage page = doc.getPage(pageNum);
            byte[] content = page.getContentBytes();
            PdfResources resources = ContentStreamWalker.safePageResources(page);
            List<List<PdfObject>> ops = ContentStreamWalker.parseOperators(content, resources);

            // Quick scan: any rendering op at BDC depth 0?
            int depth = 0;
            boolean hasUntagged = false;
            for (List<PdfObject> op : ops) {
                String cmd = op.isEmpty() ? "" : op.get(op.size()-1).toString();
                if ("BMC".equals(cmd) || "BDC".equals(cmd)) depth++;
                else if ("EMC".equals(cmd)) { if (depth > 0) depth--; }
                else if (depth == 0 && RENDERING.contains(cmd)) { hasUntagged = true; break; }
            }
            if (!hasUntagged) continue;

            // Rewrite: collect depth-0 segments and wrap in Artifact if they render
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            depth = 0;
            List<List<PdfObject>> segment = new ArrayList<>();
            boolean segHasRendering = false;

            for (List<PdfObject> op : ops) {
                String cmd = op.isEmpty() ? "" : op.get(op.size()-1).toString();
                if ("BMC".equals(cmd) || "BDC".equals(cmd)) {
                    if (depth == 0) {
                        flushSegment(out, segment, segHasRendering);
                        segment = new ArrayList<>();
                        segHasRendering = false;
                    }
                    depth++;
                    ContentStreamWalker.writeOperator(out, op);
                } else if ("EMC".equals(cmd)) {
                    if (depth > 0) depth--;
                    ContentStreamWalker.writeOperator(out, op);
                } else if (depth == 0 && ("q".equals(cmd) || "Q".equals(cmd)
                        || "BT".equals(cmd) || "ET".equals(cmd))) {
                    // Marked content must not cross graphics-state (q/Q) or
                    // text-object (BT/ET) boundaries (PDF §9.4, §14.6). Flush the
                    // current artifact segment so BMC/EMC stay within one scope.
                    flushSegment(out, segment, segHasRendering);
                    segment = new ArrayList<>();
                    segHasRendering = false;
                    ContentStreamWalker.writeOperator(out, op);
                } else if (depth == 0) {
                    segment.add(op);
                    if (RENDERING.contains(cmd)) segHasRendering = true;
                } else {
                    ContentStreamWalker.writeOperator(out, op);
                }
            }
            flushSegment(out, segment, segHasRendering);

            page.put(PdfName.Contents, new PdfStream(out.toByteArray()));
            pagesFixed++;
        }
        return pagesFixed;
    }

    private static void flushSegment(ByteArrayOutputStream out,
            List<List<PdfObject>> segment, boolean hasRendering) throws IOException {
        if (segment.isEmpty()) return;
        if (hasRendering) ContentStreamWalker.writeAscii(out, "/Artifact BMC\n");
        for (List<PdfObject> op : segment) ContentStreamWalker.writeOperator(out, op);
        if (hasRendering) ContentStreamWalker.writeAscii(out, "EMC\n");
    }

    /**
     * [H] Detect and repair "fake" tables.
     */
    static void fixTables(PdfObject node, ComplianceCounts c) {
        if (!(node instanceof PdfDictionary)) return;
        PdfDictionary n = (PdfDictionary) node;
        PdfName role = n.getAsName(PdfName.S);

        if (role != null && "Table".equals(role.getValue())) {
            int[] counts = new int[3];  // [TH count, TD count, TR count]
            countTableCells(n, counts);
            int total = counts[0] + counts[1];
            int tr = counts[2];
            boolean isFake = total <= 1 || (tr <= 1 && total <= 1);
            if (isFake) {
                flattenTableSubtree(n);
                c.tablesFlattened++;
                return;
            }
        }

        PdfObject k = n.get(PdfName.K);
        if (k instanceof com.itextpdf.kernel.pdf.PdfArray) {
            for (PdfObject kk : (com.itextpdf.kernel.pdf.PdfArray) k) {
                if (kk instanceof PdfDictionary) fixTables(kk, c);
            }
        } else if (k instanceof PdfDictionary) {
            fixTables(k, c);
        }
    }

    /** Count {TH, TD, TR} occurrences in a struct subtree. */
    static void countTableCells(PdfDictionary node, int[] counts) {
        PdfName role = node.getAsName(PdfName.S);
        if (role != null) {
            String v = role.getValue();
            if ("TH".equals(v)) counts[0]++;
            else if ("TD".equals(v)) counts[1]++;
            else if ("TR".equals(v)) counts[2]++;
        }
        PdfObject k = node.get(PdfName.K);
        if (k instanceof com.itextpdf.kernel.pdf.PdfArray) {
            for (PdfObject kk : (com.itextpdf.kernel.pdf.PdfArray) k) {
                if (kk instanceof PdfDictionary) countTableCells((PdfDictionary) kk, counts);
            }
        } else if (k instanceof PdfDictionary) {
            countTableCells((PdfDictionary) k, counts);
        }
    }

    /** Convert a /Table subtree to /Sect..//P, stripping cell-specific attrs. */
    static void flattenTableSubtree(PdfDictionary n) {
        PdfName role = n.getAsName(PdfName.S);
        if (role != null) {
            String v = role.getValue();
            if ("Table".equals(v) || "TR".equals(v) || "THead".equals(v)
                    || "TBody".equals(v) || "TFoot".equals(v)) {
                n.put(PdfName.S, new PdfName("Sect"));
            } else if ("TH".equals(v) || "TD".equals(v)) {
                n.put(PdfName.S, PdfName.P);
                n.remove(PdfName.A);
                n.remove(new PdfName("Headers"));
                n.remove(new PdfName("RowSpan"));
                n.remove(new PdfName("ColSpan"));
            }
        }
        PdfObject k = n.get(PdfName.K);
        if (k instanceof com.itextpdf.kernel.pdf.PdfArray) {
            for (PdfObject kk : (com.itextpdf.kernel.pdf.PdfArray) k) {
                if (kk instanceof PdfDictionary) flattenTableSubtree((PdfDictionary) kk);
            }
        } else if (k instanceof PdfDictionary) {
            flattenTableSubtree((PdfDictionary) k);
        }
    }

    /**
     * [C] Walk in reading order, normalise heading levels so:
     *   - the first heading is H1
     *   - no level jumps more than +1
     */
    static void fixHeadings(PdfObject node, int[] lastLevel, ComplianceCounts c) {
        if (!(node instanceof PdfDictionary)) return;
        PdfDictionary n = (PdfDictionary) node;
        PdfName role = n.getAsName(PdfName.S);
        if (role != null) {
            String s = role.getValue();
            if (s != null && s.length() == 2 && s.charAt(0) == 'H' && Character.isDigit(s.charAt(1))) {
                int lvl = s.charAt(1) - '0';
                int newLvl = lvl;
                if (lastLevel[0] == 0 && lvl > 1) {
                    newLvl = 1;
                } else if (lastLevel[0] > 0 && lvl > lastLevel[0] + 1) {
                    newLvl = lastLevel[0] + 1;
                }
                if (newLvl != lvl) {
                    n.put(PdfName.S, new PdfName("H" + newLvl));
                    c.headingsDemoted++;
                }
                lastLevel[0] = newLvl;
            }
        }
        PdfObject k = n.get(PdfName.K);
        if (k instanceof com.itextpdf.kernel.pdf.PdfArray) {
            for (PdfObject kk : (com.itextpdf.kernel.pdf.PdfArray) k) {
                if (kk instanceof PdfDictionary) fixHeadings(kk, lastLevel, c);
            }
        } else if (k instanceof PdfDictionary) {
            fixHeadings(k, lastLevel, c);
        }
    }
}
