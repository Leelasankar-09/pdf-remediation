package com.accessibility;

import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfReader;
import com.itextpdf.kernel.pdf.PdfString;
import com.itextpdf.kernel.pdf.PdfViewerPreferences;
import com.itextpdf.kernel.pdf.PdfWriter;
import com.itextpdf.kernel.pdf.WriterProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import com.accessibility.PipelineModels.PipelinePaths;

/**
 * Stage 5: Set document-level metadata (Lang, Title, DisplayDocTitle, PDF/UA XMP).
 */
class Stage5Metadata {

    static void stage5Metadata(PipelinePaths paths) throws IOException {
        System.out.println("\n[Stage 5] Metadata");
        Path src = Files.exists(paths.altEnrichedPdf) ? paths.altEnrichedPdf
                  : Files.exists(paths.injectedPdf)   ? paths.injectedPdf
                  : paths.inputPdf;
        try (PdfReader reader = new PdfReader(src.toString());
             PdfWriter writer = new PdfWriter(paths.metadataPdf.toString(), new WriterProperties().setFullCompressionMode(false));
             PdfDocument doc  = new PdfDocument(reader, writer)) {

            if (doc.getCatalog().getLang() == null
                    || doc.getCatalog().getLang().toString().isBlank()) {
                doc.getCatalog().setLang(new PdfString("en-US"));
            }
            doc.getCatalog().setViewerPreferences(
                new PdfViewerPreferences().setDisplayDocTitle(true));
            String title = doc.getDocumentInfo().getTitle();
            if (title == null || title.isBlank()) {
                String basename = paths.inputPdf.getFileName().toString().replaceFirst("\\.pdf$", "");
                doc.getDocumentInfo().setTitle(basename);
            }
            // PDF/UA-1 identification schema (veraPDF rule 5-1 / Matterhorn 6-1):
            // The XMP metadata must carry a pdfuaid:part = 1 entry.
            try {
                byte[] xmpBytes = doc.getXmpMetadata(true);
                com.itextpdf.kernel.xmp.XMPMeta xmpMeta =
                    com.itextpdf.kernel.xmp.XMPMetaFactory.parseFromBuffer(xmpBytes);
                String pdfuaNs = "http://www.aiim.org/pdfua/ns/id/";
                com.itextpdf.kernel.xmp.XMPMetaFactory.getSchemaRegistry()
                    .registerNamespace(pdfuaNs, "pdfuaid");
                xmpMeta.setPropertyInteger(pdfuaNs, "part", 1);
                doc.setXmpMetadata(xmpMeta);
                System.out.println("  PDF/UA-1 XMP identification set");
            } catch (Exception e) {
                System.err.println("  [warn] could not set PDF/UA XMP identification: " + e.getMessage());
            }
        }
        System.out.println("  Output: " + paths.metadataPdf);
    }
}
