package com.accessibility;

import com.itextpdf.kernel.pdf.PdfArray;
import com.itextpdf.kernel.pdf.PdfDictionary;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfIndirectReference;
import com.itextpdf.kernel.pdf.PdfName;
import com.itextpdf.kernel.pdf.PdfNumber;
import com.itextpdf.kernel.pdf.PdfObject;
import com.itextpdf.kernel.pdf.PdfPage;
import com.itextpdf.kernel.pdf.PdfReader;
import com.itextpdf.kernel.pdf.PdfString;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * For a specific page, dump each struct element's role + text content per MCID.
 *   mvn -q exec:java -Dexec.mainClass=com.accessibility.PdfPageChecker -Dexec.args="<file.pdf> <page>"
 */
public class PdfPageChecker {
    static PdfDocument doc;

    public static void main(String[] args) throws Exception {
        if (args.length < 2) { System.err.println("Usage: <file.pdf> <page>"); System.exit(1); }
        int targetPage = Integer.parseInt(args[1]);
        try (PdfReader r = new PdfReader(args[0]);
             PdfDocument d = new PdfDocument(r)) {
            doc = d;
            // Build mcid -> text map for the target page
            PdfPage page = d.getPage(targetPage);
            java.util.Map<Integer, StringBuilder> mcidText = new java.util.HashMap<>();
            byte[] bytes = page.getContentBytes();
            List<List<PdfObject>> ops = ContentStreamWalker.parseOperators(bytes, ContentStreamWalker.safePageResources(page));
            java.util.Deque<Integer> stack = new java.util.ArrayDeque<>();
            for (List<PdfObject> op : ops) {
                String name = ((com.itextpdf.kernel.pdf.PdfLiteral) op.get(op.size() - 1)).toString();
                int sz = op.size() - 1;
                if ("BDC".equals(name) && sz >= 2 && op.get(1) instanceof PdfDictionary) {
                    PdfObject m = ((PdfDictionary) op.get(1)).get(PdfName.MCID);
                    stack.push(m instanceof PdfNumber ? ((PdfNumber) m).intValue() : -1);
                } else if ("BMC".equals(name)) {
                    stack.push(-1);
                } else if ("EMC".equals(name)) {
                    if (!stack.isEmpty()) stack.pop();
                } else if (("Tj".equals(name) || "TJ".equals(name) || "'".equals(name) || "\"".equals(name)) && !stack.isEmpty() && stack.peek() >= 0) {
                    Integer top = stack.peek();
                    StringBuilder sb = mcidText.computeIfAbsent(top, k -> new StringBuilder());
                    for (int i = 0; i < sz; i++) {
                        PdfObject o = op.get(i);
                        if (o instanceof PdfString) sb.append(((PdfString) o).toUnicodeString());
                        else if (o instanceof PdfArray) {
                            for (PdfObject inner : (PdfArray) o) {
                                if (inner instanceof PdfString) sb.append(((PdfString) inner).toUnicodeString());
                            }
                        }
                    }
                }
            }
            // Walk struct tree; when we hit an element on target page, dump its MCID children with text
            walk(d.getStructTreeRoot().getPdfObject(), targetPage, mcidText, new HashSet<>(), "");
        }
    }

    static void walk(PdfObject obj, int targetPage, java.util.Map<Integer, StringBuilder> mcidText,
                     Set<Object> seen, String path) {
        if (obj instanceof PdfIndirectReference) obj = ((PdfIndirectReference) obj).getRefersTo(true);
        if (obj == null || seen.contains(obj)) return;
        seen.add(obj);
        if (!(obj instanceof PdfDictionary)) return;
        PdfDictionary dict = (PdfDictionary) obj;
        PdfName role = dict.getAsName(PdfName.S);
        String roleStr = role == null ? "?" : role.getValue();
        PdfDictionary pgDict = dict.getAsDictionary(PdfName.Pg);
        boolean isThisPage = pgDict != null && doc.getPageNumber(pgDict) == targetPage;
        PdfObject k = dict.get(PdfName.K);
        String newPath = path + "/" + roleStr;
        if (isThisPage) {
            // Collect the mcids inside this element (direct only)
            java.util.List<Integer> mcids = new java.util.ArrayList<>();
            collectDirectMcids(k, mcids);
            if (!mcids.isEmpty()) {
                System.out.printf("%s%n", newPath);
                for (int m : mcids) {
                    String txt = mcidText.getOrDefault(m, new StringBuilder()).toString();
                    System.out.printf("    MCID %-3d text=%s%n", m, txt.isEmpty() ? "(no text)" : "\"" + trunc(txt, 80) + "\"");
                }
            }
        }
        // Recurse
        recurseK(k, targetPage, mcidText, seen, newPath);
    }

    static void collectDirectMcids(PdfObject k, java.util.List<Integer> out) {
        if (k == null) return;
        if (k instanceof PdfIndirectReference) k = ((PdfIndirectReference) k).getRefersTo(true);
        if (k instanceof PdfNumber) { out.add(((PdfNumber) k).intValue()); return; }
        if (k instanceof PdfArray) {
            for (PdfObject inner : (PdfArray) k) {
                PdfObject r = inner;
                if (r instanceof PdfIndirectReference) r = ((PdfIndirectReference) r).getRefersTo(true);
                if (r instanceof PdfNumber) out.add(((PdfNumber) r).intValue());
                else if (r instanceof PdfDictionary) {
                    PdfDictionary d = (PdfDictionary) r;
                    PdfName type = d.getAsName(PdfName.Type);
                    if (type != null && ("MCR".equals(type.getValue()) || "OBJR".equals(type.getValue()))) {
                        PdfObject m = d.get(PdfName.MCID);
                        if (m instanceof PdfNumber) out.add(((PdfNumber) m).intValue());
                    }
                }
            }
        } else if (k instanceof PdfDictionary) {
            PdfDictionary d = (PdfDictionary) k;
            PdfName type = d.getAsName(PdfName.Type);
            if (type != null && ("MCR".equals(type.getValue()) || "OBJR".equals(type.getValue()))) {
                PdfObject m = d.get(PdfName.MCID);
                if (m instanceof PdfNumber) out.add(((PdfNumber) m).intValue());
            }
        }
    }

    static void recurseK(PdfObject k, int targetPage, java.util.Map<Integer, StringBuilder> mcidText,
                         Set<Object> seen, String path) {
        if (k == null) return;
        if (k instanceof PdfIndirectReference) k = ((PdfIndirectReference) k).getRefersTo(true);
        if (k instanceof PdfArray) {
            for (PdfObject inner : (PdfArray) k) recurseK(inner, targetPage, mcidText, seen, path);
        } else if (k instanceof PdfDictionary) {
            PdfDictionary d = (PdfDictionary) k;
            PdfName type = d.getAsName(PdfName.Type);
            if (type == null || !("MCR".equals(type.getValue()) || "OBJR".equals(type.getValue()))) {
                walk(d, targetPage, mcidText, seen, path);
            }
        }
    }

    static String trunc(String s, int n) { return s.length() <= n ? s : s.substring(0, n) + "..."; }
}
