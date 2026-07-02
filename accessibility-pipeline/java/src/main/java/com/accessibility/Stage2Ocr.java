package com.accessibility;

import com.itextpdf.io.font.constants.StandardFonts;
import com.itextpdf.io.source.ByteArrayOutputStream;
import com.itextpdf.kernel.font.PdfFont;
import com.itextpdf.kernel.font.PdfFontFactory;
import com.itextpdf.kernel.geom.Rectangle;
import com.itextpdf.kernel.pdf.PdfDictionary;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfName;
import com.itextpdf.kernel.pdf.PdfPage;
import com.itextpdf.kernel.pdf.PdfReader;
import com.itextpdf.kernel.pdf.PdfStream;
import com.itextpdf.kernel.pdf.PdfWriter;
import com.itextpdf.kernel.pdf.WriterProperties;
import com.itextpdf.kernel.pdf.tagging.StandardRoles;
import com.itextpdf.kernel.pdf.tagutils.TagTreePointer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.accessibility.PipelineModels.PipelinePaths;
import com.accessibility.PipelineModels.OcrBlock;

/**
 * Stage 2 (OCR path): OCR scanned PDFs using Gemini Vision, then build a tagged PDF.
 */
class Stage2Ocr {

    static void stage2Ocr(PipelinePaths paths, String apiKey) throws IOException {
        System.out.println("\n[Stage 2] OCR — extracting text from scanned pages");
        GeminiClient gemini = new GeminiClient(apiKey);
        List<List<OcrBlock>> allPageBlocks = new ArrayList<>();

        try (PageRenderer renderer = new PageRenderer(paths.inputPdf);
             PdfReader reader = new PdfReader(paths.inputPdf.toString());
             PdfDocument doc  = new PdfDocument(reader)) {

            int n = doc.getNumberOfPages();
            System.out.printf("  OCR'ing %d pages via Gemini Vision...%n", n);
            AtomicInteger done = new AtomicInteger(0);
            ExecutorService pool = Executors.newFixedThreadPool(4);
            List<java.util.concurrent.Future<List<OcrBlock>>> futures = new ArrayList<>();

            for (int p = 1; p <= n; p++) {
                final int pageNum = p;
                final double pw = doc.getPage(p).getMediaBox().getWidth();
                final double ph = doc.getPage(p).getMediaBox().getHeight();
                futures.add(pool.submit(() -> {
                    try {
                        byte[] png = renderer.renderRegion(pageNum,
                            new double[]{0, 0, pw, ph}, 0, 0);
                        List<OcrBlock> blocks = gemini.ocrPage(png);
                        System.out.printf("  [%d/%d] page %d: %d blocks%n",
                            done.incrementAndGet(), n, pageNum, blocks.size());
                        return blocks;
                    } catch (Exception e) {
                        System.err.printf("  [warn] page %d OCR failed: %s%n", pageNum, e.getMessage());
                        return new ArrayList<>();
                    }
                }));
            }
            pool.shutdown();
            pool.awaitTermination(10, java.util.concurrent.TimeUnit.MINUTES);
            for (var f : futures) {
                try { allPageBlocks.add(f.get()); }
                catch (Exception e) { allPageBlocks.add(new ArrayList<>()); }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("OCR interrupted", e);
        }

        buildOcrTaggedPdf(paths, allPageBlocks);
        System.out.println("  Output: " + paths.altEnrichedPdf);
    }

    static void buildOcrTaggedPdf(PipelinePaths paths, List<List<OcrBlock>> allPageBlocks)
            throws IOException {
        try (PdfReader reader = new PdfReader(paths.inputPdf.toString());
             PdfWriter writer = new PdfWriter(paths.altEnrichedPdf.toString(), new WriterProperties().setFullCompressionMode(false));
             PdfDocument doc  = new PdfDocument(reader, writer)) {

            doc.setTagged();

            PdfFont helv = PdfFontFactory.createFont(StandardFonts.HELVETICA);
            helv.makeIndirect(doc);

            for (int pageNum = 1; pageNum <= doc.getNumberOfPages(); pageNum++) {
                List<OcrBlock> blocks = pageNum <= allPageBlocks.size()
                    ? allPageBlocks.get(pageNum - 1) : Collections.emptyList();
                PdfPage page = doc.getPage(pageNum);

                byte[] existing = page.getContentBytes();
                ByteArrayOutputStream pageStream = new ByteArrayOutputStream();
                if (existing != null && existing.length > 0) {
                    ContentStreamWalker.writeAscii(pageStream, "/Artifact BMC\n");
                    pageStream.write(existing);
                    ContentStreamWalker.writeAscii(pageStream, "\nEMC\n");
                }

                if (blocks.isEmpty()) {
                    page.put(PdfName.Contents,
                        new PdfStream(pageStream.toByteArray()));
                    continue;
                }

                PdfDictionary resObj = page.getResources().getPdfObject();
                PdfDictionary fontRes = resObj.getAsDictionary(PdfName.Font);
                if (fontRes == null) {
                    fontRes = new PdfDictionary();
                    resObj.put(PdfName.Font, fontRes);
                }
                fontRes.put(new PdfName("OCRF"), helv.getPdfObject());

                TagTreePointer tp = new TagTreePointer(doc);
                tp.setPageForTagging(page);
                tp.addTag(StandardRoles.PART);
                int[] mcids = new int[blocks.size()];
                for (int j = 0; j < blocks.size(); j++) {
                    OcrBlock block = blocks.get(j);
                    if ("Li".equalsIgnoreCase(block.tag) || "LI".equals(block.tag)) {
                        tp.addTag(StandardRoles.L);
                        tp.addTag(StandardRoles.LI);
                        tp.addTag(StandardRoles.LBODY);
                        mcids[j] = ContentStreamWalker.obtainMcid(tp);
                        tp.moveToParent(); tp.moveToParent(); tp.moveToParent();
                    } else {
                        tp.addTag(ContentStreamWalker.toRole(block.tag));
                        mcids[j] = ContentStreamWalker.obtainMcid(tp);
                        tp.moveToParent();
                    }
                }
                tp.moveToParent(); // out of Part

                Rectangle media = page.getMediaBox();
                float pageHeight = media.getHeight();

                ContentStreamWalker.writeAscii(pageStream, "BT\n/OCRF 1 Tf\n3 Tr\n");
                ContentStreamWalker.writeAscii(pageStream, String.format(Locale.ROOT,
                    "%.2f %.2f Td\n", 50f, pageHeight - 50f));

                for (int j = 0; j < blocks.size(); j++) {
                    OcrBlock block = blocks.get(j);
                    String role = ContentStreamWalker.toRole(block.tag);
                    String actualHex = ContentStreamWalker.toUtf16BeHex(block.text);
                    ContentStreamWalker.writeAscii(pageStream, String.format(
                        "/%s <</MCID %d /ActualText %s>> BDC\n( ) Tj\n0 -14 Td\nEMC\n",
                        role, mcids[j], actualHex));
                }
                ContentStreamWalker.writeAscii(pageStream, "ET\n");

                page.put(PdfName.Contents, new PdfStream(pageStream.toByteArray()));
                System.out.printf("  page %d: %d blocks embedded%n", pageNum, blocks.size());
            }
        }
    }
}
