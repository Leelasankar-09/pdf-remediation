package com.accessibility;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import javax.imageio.ImageIO;

import com.accessibility.PipelineModels.RenderTask;

/**
 * Page renderer using PDFBox.
 *
 * iText 8 doesn't render to images. We open the PDF once with PDFBox and
 * crop a region per component.
 */
class PageRenderer implements AutoCloseable {
    private final org.apache.pdfbox.pdmodel.PDDocument doc;
    private final org.apache.pdfbox.rendering.PDFRenderer renderer;
    private final float dpi = 110f;   // ~1.5x at 72dpi base — matches Python pipeline
    // PDFBox's PDPageTree.get(int) and PDFRenderer.renderImageWithDPI are NOT
    // thread-safe (they mutate internal walker state). Resolve every PDPage
    // once at construction, cache one full-page render per page, and
    // synchronize on the renderer.
    private final org.apache.pdfbox.pdmodel.PDPage[] pages;
    private final BufferedImage[] pageImages;

    PageRenderer(Path pdfFile) throws IOException {
        this.doc = org.apache.pdfbox.Loader.loadPDF(pdfFile.toFile());
        this.renderer = new org.apache.pdfbox.rendering.PDFRenderer(doc);
        int n = doc.getNumberOfPages();
        this.pages = new org.apache.pdfbox.pdmodel.PDPage[n];
        this.pageImages = new BufferedImage[n];
        // Pre-walk the page tree once on the main thread to materialise refs.
        int idx = 0;
        for (org.apache.pdfbox.pdmodel.PDPage p : doc.getPages()) {
            if (idx < n) this.pages[idx++] = p;
        }
    }

    private BufferedImage getPageImage(int pageNum) throws IOException {
        int idx = pageNum - 1;
        BufferedImage cached = pageImages[idx];
        if (cached != null) return cached;
        synchronized (this) {
            cached = pageImages[idx];
            if (cached != null) return cached;
            BufferedImage rendered = renderer.renderImageWithDPI(idx, dpi);
            pageImages[idx] = rendered;
            return rendered;
        }
    }

    /**
     * Render the region [bbox] (in PDF coords, bottom-up) with padding,
     * return PNG bytes. PDFBox renders top-down, so we flip Y.
     */
    byte[] renderRegion(int pageNum, double[] bbox, double padX, double padY) throws IOException {
        org.apache.pdfbox.pdmodel.PDPage page = pages[pageNum - 1];
        org.apache.pdfbox.pdmodel.common.PDRectangle media = page.getMediaBox();
        double pageWidth  = media.getWidth();
        double pageHeight = media.getHeight();

        double x0 = Math.max(0, bbox[0] - padX);
        double y0 = Math.max(0, bbox[1] - padY);
        double x1 = Math.min(pageWidth, bbox[2] + padX);
        double y1 = Math.min(pageHeight, bbox[3] + padY);
        if (x1 - x0 < 2 || y1 - y0 < 2) {
            BufferedImage bi = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
            return toPng(bi);
        }

        BufferedImage full = getPageImage(pageNum);
        double scale = dpi / 72.0;
        int imgX = (int) Math.floor(x0 * scale);
        int imgY = (int) Math.floor((pageHeight - y1) * scale);   // flip Y
        int imgW = (int) Math.ceil((x1 - x0) * scale);
        int imgH = (int) Math.ceil((y1 - y0) * scale);
        imgX = Math.max(0, Math.min(imgX, full.getWidth() - 1));
        imgY = Math.max(0, Math.min(imgY, full.getHeight() - 1));
        imgW = Math.max(1, Math.min(imgW, full.getWidth() - imgX));
        imgH = Math.max(1, Math.min(imgH, full.getHeight() - imgY));
        BufferedImage crop = full.getSubimage(imgX, imgY, imgW, imgH);
        return toPng(crop);
    }

    /** Render the full page as a clean PNG — no annotation boxes. */
    byte[] renderPageClean(int pageNum) throws IOException {
        return toPng(getPageImage(pageNum));
    }

    /**
     * Render the full page and overlay numbered orange bounding boxes for each RenderTask.
     * Returns PNG bytes of the annotated page image.
     */
    byte[] renderPageWithBoxes(int pageNum, List<RenderTask> tasks) throws IOException {
        BufferedImage full = getPageImage(pageNum);
        org.apache.pdfbox.pdmodel.PDPage page = pages[pageNum - 1];
        org.apache.pdfbox.pdmodel.common.PDRectangle media = page.getMediaBox();
        double pageHeight = media.getHeight();
        double scale = dpi / 72.0;

        BufferedImage copy = new BufferedImage(full.getWidth(), full.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = copy.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.drawImage(full, 0, 0, null);
        g.setStroke(new BasicStroke(2f));
        g.setFont(new Font("SansSerif", Font.BOLD, 13));

        for (int i = 0; i < tasks.size(); i++) {
            double[] b = tasks.get(i).bbox;
            int rx = (int) Math.round(b[0] * scale);
            int ry = (int) Math.round((pageHeight - b[3]) * scale);  // flip Y
            int rw = (int) Math.round((b[2] - b[0]) * scale);
            int rh = (int) Math.round((b[3] - b[1]) * scale);
            rx = Math.max(0, Math.min(rx, copy.getWidth() - 1));
            ry = Math.max(0, Math.min(ry, copy.getHeight() - 1));
            rw = Math.max(1, Math.min(rw, copy.getWidth() - rx));
            rh = Math.max(1, Math.min(rh, copy.getHeight() - ry));

            g.setColor(new Color(255, 140, 0));
            g.drawRect(rx, ry, rw, rh);

            String label = String.valueOf(i + 1);
            g.setColor(new Color(255, 140, 0));
            g.fillRect(rx, ry, 18, 17);
            g.setColor(Color.WHITE);
            g.drawString(label, rx + 2, ry + 13);
        }
        g.dispose();
        return toPng(copy);
    }

    private byte[] toPng(BufferedImage img) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        ImageIO.write(img, "PNG", out);
        return out.toByteArray();
    }

    @Override public void close() throws IOException { doc.close(); }
}
