package com.accessibility;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.accessibility.PipelineModels.OcrBlock;

/**
 * Gemini Vision client.
 *
 * Posts an inline PNG + prompt to gemini-2.5-flash and parses the JSON
 * classification reply. Uses java.net.http (built into JDK 11+, no extra dep).
 */
class GeminiClient {
    private static final String ENDPOINT =
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent";
    private final HttpClient http;
    private final String apiKey;
    private final ObjectMapper om = new ObjectMapper();

    GeminiClient(String apiKey) {
        this.apiKey = apiKey;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20))
            .build();
    }

    Map<String, Object> classify(byte[] pngBytes, String textPreview, Double fontSize, Double bodyFs,
            double[] bbox, double pageW, double pageH)
            throws IOException, InterruptedException {
        return callGemini(buildPrompt(textPreview, fontSize, bodyFs, bbox, pageW, pageH), pngBytes);
    }

    /** Classify a figure image and return {classification, alt_text, actual_text}. */
    Map<String, Object> altText(byte[] pngBytes) throws IOException, InterruptedException {
        String prompt =
            "You are analyzing a graphic element extracted from a PDF page for accessibility alt text generation.\n\n"
          + "The image shows a CROPPED REGION with extra padding added around the graphic — so you will likely see "
          + "surrounding text (titles, captions, labels, nearby paragraphs) at the edges. This context is intentionally "
          + "included to help you understand what the graphic is about.\n\n"
          + "YOUR TASK: Write alt text for the CENTRAL GRAPHIC only (the photo, chart, illustration, diagram, logo, or icon "
          + "at the center of the image). Use the surrounding text as context clues — for example, a nearby title tells you "
          + "what a chart is measuring, a caption tells you who is in a photo. But do NOT describe the surrounding text itself.\n\n"
          + "Return ONLY valid JSON:\n"
          + "{\n"
          + "  \"classification\": \"informative\" | \"decorative\" | \"contains_text\",\n"
          + "  \"alt_text\": \"concise 1-2 sentence description of the central graphic; empty string if decorative\",\n"
          + "  \"actual_text\": \"literal text rendered INSIDE the graphic itself (e.g. chart labels, logo text, infographic text), or null\"\n"
          + "}\n\n"
          + "Classification rules:\n"
          + "- \"informative\": a meaningful photo, illustration, chart, diagram, map, or graphic that conveys information. "
          + "Describe what it shows using context from surrounding text where helpful. No 'image of' or 'picture of' prefix.\n"
          + "- \"decorative\": a purely decorative element — solid color block, thin divider line, ornamental border, "
          + "gradient background, repeating pattern. These need no description.\n"
          + "- \"contains_text\": the graphic itself contains readable embedded text (logo with words, infographic with "
          + "statistics, banner headline, chart with axis labels as part of the image). Provide BOTH alt_text AND actual_text.\n\n"
          + "Be specific. Use surrounding context to write meaningful alt text — "
          + "'Bar chart showing 17% increase in certified vendors in FY2025' is far better than 'bar chart'.";
        return callGemini(prompt, pngBytes);
    }

    /** Shared HTTP call — returns the raw text from Gemini's first part. */
    private String rawRequest(String prompt, byte[] pngBytes)
            throws IOException, InterruptedException {
        String b64 = Base64.getEncoder().encodeToString(pngBytes);
        Map<String, Object> textPart  = new LinkedHashMap<>(); textPart.put("text", prompt);
        Map<String, Object> inlineData = new LinkedHashMap<>();
        inlineData.put("mimeType", "image/png"); inlineData.put("data", b64);
        Map<String, Object> imagePart = new LinkedHashMap<>(); imagePart.put("inlineData", inlineData);
        Map<String, Object> content   = new LinkedHashMap<>();
        content.put("parts", Arrays.asList(textPart, imagePart));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("contents", Collections.singletonList(content));
        Map<String, Object> genCfg = new LinkedHashMap<>();
        genCfg.put("temperature", 0);
        genCfg.put("responseMimeType", "application/json");
        body.put("generationConfig", genCfg);
        byte[] payload = om.writeValueAsBytes(body);
        HttpRequest req = HttpRequest.newBuilder(URI.create(ENDPOINT + "?key=" + apiKey))
            .timeout(Duration.ofSeconds(90))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
            .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() / 100 != 2)
            throw new IOException("Gemini HTTP " + resp.statusCode() + ": " +
                resp.body().substring(0, Math.min(200, resp.body().length())));
        JsonNode root = om.readTree(resp.body());
        JsonNode parts = root.path("candidates").path(0).path("content").path("parts");
        if (!parts.isArray() || parts.size() == 0) return "{}";
        String text = parts.get(0).path("text").asText("").trim();
        if (text.startsWith("```")) {
            int nl = text.indexOf('\n'), end = text.lastIndexOf("```");
            if (nl > 0 && end > nl) text = text.substring(nl + 1, end).trim();
        }
        return text;
    }

    /** Shared HTTP helper — both classify() and altText() funnel through this. */
    private Map<String, Object> callGemini(String prompt, byte[] pngBytes)
            throws IOException, InterruptedException {
        String text = rawRequest(prompt, pngBytes);
        if (text.isEmpty() || text.equals("{}")) return Collections.emptyMap();
        return om.readValue(text, Map.class);
    }

    /** OCR a full-page image; returns tagged text blocks in reading order. */
    @SuppressWarnings("unchecked")
    List<OcrBlock> ocrPage(byte[] pngBytes) throws IOException, InterruptedException {
        String prompt =
            "This is a scanned document page image. Extract ALL visible text in reading order.\n" +
            "Return a JSON array. Each element: {\"tag\": \"...\", \"text\": \"...\"}\n" +
            "tag values — H1: main title/chapter header, H2: section heading, " +
            "H3: subsection, H4: sub-subsection, P: body paragraph or any text, " +
            "Li: bulleted/numbered list item, Caption: figure or table caption.\n" +
            "Preserve the original text exactly. If no text is visible, return [].\n" +
            "Return ONLY a valid JSON array, no markdown fences, no explanation.";
        String raw = rawRequest(prompt, pngBytes);
        if (raw.isEmpty() || raw.equals("[]") || raw.equals("{}")) return new ArrayList<>();
        try {
            List<Map<String,Object>> items = om.readValue(raw,
                om.getTypeFactory().constructCollectionType(List.class, Map.class));
            List<OcrBlock> result = new ArrayList<>();
            for (Map<String,Object> item : items) {
                OcrBlock b = new OcrBlock();
                b.tag  = String.valueOf(item.getOrDefault("tag",  "P"));
                b.text = String.valueOf(item.getOrDefault("text", "")).trim();
                if (!b.text.isEmpty()) result.add(b);
            }
            return result;
        } catch (Exception e) {
            System.err.println("  [warn] OCR JSON parse failed: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * Full-page classification: send the annotated page image + box summaries,
     * get back a JSON array with pdf_tag, level, and reading_order for each box.
     */
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> classifyPage(byte[] pagePng, List<String> boxSummaries,
            double bodyFs, double pageW, double pageH)
            throws IOException, InterruptedException {
        StringBuilder sb = new StringBuilder();
        sb.append("You are tagging PDF blocks for accessibility. The image shows a full PDF page.\n");
        sb.append("Numbered orange boxes mark each untagged block. Classify every box.\n\n");
        sb.append(String.format(Locale.ROOT,
            "Page size: %.0f×%.0fpt. Body font baseline: ~%.1fpt.\n\n", pageW, pageH, bodyFs));
        sb.append("Boxes to classify:\n");
        for (String s : boxSummaries) sb.append(s).append("\n");
        sb.append("\nReturn a JSON array — one entry per box, in READING ORDER (left→right, top→bottom):\n");
        sb.append("[\n  {\"box\": <number>, \"pdf_tag\": \"...\", \"level\": <null|1-6>, \"reading_order\": <1-based position>},\n  ...\n]\n\n");
        sb.append("pdf_tag values:\n");
        sb.append("- H1: dominant page/section heading (largest, most visually prominent text)\n");
        sb.append("- H2: secondary section heading — clearly subordinate to H1\n");
        sb.append("- H3: subsection heading OR table-of-contents entry (chapter name + page number)\n");
        sb.append("- H4: bold paragraph-intro heading or bold stats sentence leading into body text\n");
        sb.append("- H5: labeled sub-section marker (e.g., 'Key Performance Indicators:')\n");
        sb.append("- H6: short bold data label in a KPI/metrics panel\n");
        sb.append("- P: flowing body paragraph, image caption, footnote — NOT short bold lines\n");
        sb.append("- LI: list item with visible bullet, number, or dash prefix\n");
        sb.append("- Figure: photo, illustration, chart, logo, icon, decorative graphic\n");
        sb.append("- Artifact: page number, running header/footer, thin decorative rule, watermark\n");
        sb.append("- TH/TD: cells inside a visible table grid\n\n");
        sb.append("Extra cues for newsletters/reports:\n");
        sb.append("  • ToC page entries (chapter title + page number) → H3\n");
        sb.append("  • Bold sentence opening a data/stats section → H4\n");
        sb.append("  • Short bold label above or beside a number/chart → H6\n\n");
        sb.append("Every box must appear exactly once in the array. reading_order is 1-based across all boxes on this page.\n");
        sb.append("Return ONLY a valid JSON array, no markdown fences, no explanation.");

        String raw = rawRequest(sb.toString(), pagePng);
        if (raw.isEmpty() || raw.equals("[]") || raw.equals("{}")) return new ArrayList<>();
        try {
            return (List<Map<String, Object>>) om.readValue(raw,
                om.getTypeFactory().constructCollectionType(List.class, Map.class));
        } catch (Exception e) {
            System.err.println("  [warn] classifyPage JSON parse failed: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * Free-form page classification: Gemini detects ALL content blocks on its own,
     * returning bboxes, tag types, and reading order with no pre-drawn boxes.
     */
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> classifyPageFreeForm(byte[] pagePng, double pageW, double pageH)
            throws IOException, InterruptedException {
        String prompt =
            "You are analyzing a PDF page to generate accessibility tags.\n\n"
          + "YOUR TASK: Identify EVERY content block on this page — headings, paragraphs, "
          + "images, lists, decorative elements. For each block provide:\n"
          + "  tag_type: one of H1 H2 H3 H4 H5 H6 P Figure L Artifact\n"
          + "  reading_order: integer 1,2,3... (sequential, no gaps, no duplicates).\n"
          + "    Assign numbers in the order a person would actually READ the page:\n"
          + "    • Single-column page: strictly top→bottom.\n"
          + "    • Two-column layout: finish the ENTIRE left column (all items, top→bottom)\n"
          + "      BEFORE assigning any number to a right-column item.\n"
          + "      WRONG: left-top=1, right-top=2, left-mid=3  ← never interleave columns\n"
          + "      RIGHT:  left-top=1, left-mid=2, left-bot=3, right-top=4, right-mid=5\n"
          + "    • Page header/title at the very top of the page → order 1 (or 2 if a top artifact comes first)\n"
          + "    • Figures/images: number them at the point they appear in the column flow\n"
          + "    • Artifacts (header bands, footer bars, page numbers, decorative rules) → LAST\n"
          + "  bbox: [y_min, x_min, y_max, x_max] as integers 0–1000\n"
          + "    0,0 = top-left corner   1000,1000 = bottom-right corner\n"
          + "    Draw the box TIGHT around the content block only, not surrounding whitespace.\n\n"
          + "Tag type guide:\n"
          + "  H1: DOCUMENT or CHAPTER title ONLY. Use H1 at most once per page, and only "
          + "      when the page is clearly a title page or opening a brand-new major chapter. "
          + "      A heading is NOT H1 just because it is the largest text on the page.\n"
          + "  H2: primary section heading on the page — the main heading for a content page "
          + "      in a flowing document. Most pages should use H2, not H1.\n"
          + "  H3–H6: subheadings in decreasing visual prominence/size. Use H6 for very small "
          + "      labels that describe a statistic or metric (e.g. '% of goals met')\n"
          + "  P: body paragraph, caption, footnote, label, short name/title under a photo, "
          + "      page number entries in a table of contents\n"
          + "  Figure: photograph, chart/graph, diagram, logo, icon, illustration — "
          + "      visual content where the PRIMARY meaning comes from the IMAGE itself, "
          + "      NOT from reading text inside it.\n"
          + "      CRITICAL: If there are multiple distinct photos/images on the page, "
          + "      EACH one must be its OWN Figure block with its own bbox. "
          + "      A collage of 4 photos arranged together = ONE Figure (the whole collage). "
          + "      A standalone photo separate from the collage = a SEPARATE Figure. "
          + "      A large background image containing other images = its own Figure. "
          + "      NEVER merge unrelated or spatially separate images into one Figure bbox. "
          + "      Count every distinct visual image unit and return a separate Figure for each.\n"
          + "  L: bullet list or numbered list — use this when you see a vertical sequence "
          + "      of items each starting with a bullet •, dash -, number, or checkmark, "
          + "      even if the background is colored. If it has list-like items, it is L.\n"
          + "  Artifact: ONLY for repeating page furniture:\n"
          + "      - Running header or footer band (thin horizontal strip at the very top "
          + "        0–5% of the page, or at the very bottom 92–100% of the page)\n"
          + "      - Page numbers and website URLs in the footer zone\n"
          + "      - Pure decorative lines/rules with NO informational content\n\n"
          + "IMPORTANT RULES:\n"
          + "1. ONE BLOCK = ONE PARAGRAPH. Each visually separate paragraph of body text "
          + "   MUST be its own P block with its own tight bbox. NEVER group multiple "
          + "   paragraphs into a single P block. If you see 4 paragraphs, return 4 P entries.\n"
          + "2. TIGHT BBOXES: Each bbox must wrap ONLY its own content. Do not extend a bbox "
          + "   to cover whitespace, adjacent paragraphs, or other blocks. A bbox that is "
          + "   taller than a single paragraph is WRONG.\n"
          + "3. FONT ENCODING: Some PDFs use custom fonts that display as garbled/symbol "
          + "   characters in the image. If text looks unreadable, use VISUAL SIZE and "
          + "   POSITION to assign the tag — do NOT default everything to P.\n"
          + "4. TABLE OF CONTENTS pages: Two-column layouts listing section names with page "
          + "   numbers are NOT lists. Each section name entry is H3, each page number is P.\n"
          + "5. STATISTICS/METRICS: A large number (47%, $1.2M, etc.) with a small label "
          + "   below it is a data callout — the number is H2 or H3 (never H1), "
          + "   the label is H6 or P.\n"
          + "6. NAMES UNDER PHOTOS: Short text directly below a photo (person name + title) "
          + "   is P, not Artifact.\n"
          + "7. DO NOT mark content as Artifact unless it is clearly repeating page furniture "
          + "   (header/footer band). When in doubt, use P.\n"
          + "8. DO NOT tag a text block as Figure just because it has a colored background "
          + "   or border. If it contains readable text (body copy, list items, headings), "
          + "   tag it as P, L, or the appropriate heading — not Figure.\n\n"
          + "Return ONLY a JSON array — no markdown fences, no explanation:\n"
          + "[{\"tag_type\":\"H1\",\"reading_order\":1,\"bbox\":[20,50,80,950]}, ...]\n";

        String raw = rawRequest(prompt, pagePng);
        if (raw.isEmpty() || raw.equals("[]") || raw.equals("{}")) return new ArrayList<>();
        try {
            return (List<Map<String, Object>>) om.readValue(raw,
                om.getTypeFactory().constructCollectionType(List.class, Map.class));
        } catch (Exception e) {
            System.err.println("  [warn] classifyPageFreeForm JSON parse failed: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * Full-page classification for partially-tagged pages: sends the page image along
     * with the bboxes of already-tagged regions. Gemini returns reading_order for
     * existing regions AND tag_type + bbox for any new untagged regions it finds.
     *
     * @param pagePng       full-page PNG bytes
     * @param pageW         page width in PDF points
     * @param pageH         page height in PDF points
     * @param existingBboxes list of existing tagged regions in PDF coords [x0, y0, x1, y1]
     *                       (bottom-up, i.e. y0 < y1 and y=0 is the bottom of the page)
     * @return combined list of block maps; existing blocks have {@code is_existing:true},
     *         new blocks have {@code is_existing:false} and include {@code tag_type}.
     */
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> classifyPageWithExisting(byte[] pagePng, double pageW, double pageH,
            List<double[]> existingBboxes) throws IOException, InterruptedException {

        // Convert each existing bbox from PDF coords (bottom-up) to image coords (0-1000, top-down)
        List<int[]> imgBboxes = new ArrayList<>();
        for (double[] b : existingBboxes) {
            double pdfX0 = b[0], pdfY0 = b[1], pdfX1 = b[2], pdfY1 = b[3];
            // pdfY1 = top (larger y in PDF bottom-up space), pdfY0 = bottom
            int imgYMin = (int) Math.round((1.0 - pdfY1 / pageH) * 1000);
            int imgXMin = (int) Math.round((pdfX0 / pageW) * 1000);
            int imgYMax = (int) Math.round((1.0 - pdfY0 / pageH) * 1000);
            int imgXMax = (int) Math.round((pdfX1 / pageW) * 1000);
            imgBboxes.add(new int[]{imgYMin, imgXMin, imgYMax, imgXMax});
        }

        StringBuilder sb = new StringBuilder();
        sb.append("You are analyzing a PDF page to generate accessibility tags.\n\n");
        sb.append("This page is PARTIALLY TAGGED. The following regions are ALREADY tagged in the PDF "
                + "(do NOT generate new tags for them):\n\n");
        for (int i = 0; i < imgBboxes.size(); i++) {
            int[] ib = imgBboxes.get(i);
            sb.append(String.format(Locale.ROOT, "  Existing region %d: bbox=[%d,%d,%d,%d]%n",
                i + 1, ib[0], ib[1], ib[2], ib[3]));
        }
        sb.append("\nYOUR TASK: Return a single JSON array covering ALL content on the page — "
                + "both the existing regions above AND any new untagged regions you detect.\n\n");
        sb.append("For EXISTING regions (listed above):\n");
        sb.append("  {\"is_existing\": true, \"bbox\": [yMin,xMin,yMax,xMax], \"reading_order\": N}\n");
        sb.append("  - Use the EXACT bbox values listed above. Do NOT change them.\n");
        sb.append("  - Do NOT include tag_type for existing regions.\n\n");
        sb.append("For NEW untagged regions you detect:\n");
        sb.append("  {\"is_existing\": false, \"tag_type\": \"...\", \"bbox\": [yMin,xMin,yMax,xMax], \"reading_order\": N}\n");
        sb.append("  - tag_type: one of H1 H2 H3 H4 H5 H6 P Figure L Artifact\n");
        sb.append("  - Draw the bbox TIGHT around the new content only.\n\n");
        sb.append("reading_order: global 1-based integer across the WHOLE page (existing + new combined).\n");
        sb.append("  Assign numbers in the order a person would actually READ the page:\n");
        sb.append("  • Single-column page: strictly top→bottom.\n");
        sb.append("  • Two-column layout: finish the ENTIRE left column before any right-column item.\n");
        sb.append("  • Artifacts (header bands, footer bars, page numbers) → LAST\n\n");
        sb.append("bbox format: [y_min, x_min, y_max, x_max] as integers 0–1000\n");
        sb.append("  0,0 = top-left corner   1000,1000 = bottom-right corner\n\n");
        sb.append("Tag type guide (for new untagged regions only):\n");
        sb.append("  H1: DOCUMENT or CHAPTER title ONLY. Use H1 at most once per page, and only "
                + "when the page is clearly a title page or opening a brand-new major chapter. "
                + "A heading is NOT H1 just because it is the largest text on the page.\n");
        sb.append("  H2: primary section heading on the page — the main heading for a content page "
                + "in a flowing document. Most pages should use H2, not H1.\n");
        sb.append("  H3–H6: subheadings in decreasing visual prominence/size. Use H6 for very small "
                + "labels that describe a statistic or metric (e.g. '% of goals met')\n");
        sb.append("  P: body paragraph, caption, footnote, label, short name/title under a photo, "
                + "page number entries in a table of contents\n");
        sb.append("  Figure: photograph, chart/graph, diagram, logo, icon, illustration — "
                + "visual content where the PRIMARY meaning comes from the IMAGE itself, "
                + "NOT from reading text inside it.\n");
        sb.append("  L: bullet list or numbered list — use this when you see a vertical sequence "
                + "of items each starting with a bullet, dash, number, or checkmark.\n");
        sb.append("  Artifact: ONLY for repeating page furniture:\n");
        sb.append("      - Running header or footer band (thin horizontal strip at the very top "
                + "0–5% of the page, or at the very bottom 92–100% of the page)\n");
        sb.append("      - Page numbers and website URLs in the footer zone\n");
        sb.append("      - Pure decorative lines/rules with NO informational content\n\n");
        sb.append("IMPORTANT RULES:\n");
        sb.append("1. ONE BLOCK = ONE PARAGRAPH. Each visually separate paragraph of body text "
                + "MUST be its own P block. NEVER group multiple paragraphs into a single P block.\n");
        sb.append("2. TIGHT BBOXES: Each new bbox must wrap ONLY its own content.\n");
        sb.append("3. Do NOT generate new entries for regions that are already in the 'Existing regions' list above.\n");
        sb.append("4. DO NOT mark content as Artifact unless it is clearly repeating page furniture.\n\n");
        sb.append("Return ONLY a JSON array — no markdown fences, no explanation:\n");
        sb.append("[{\"is_existing\":true,\"bbox\":[20,50,80,950],\"reading_order\":1}, "
                + "{\"is_existing\":false,\"tag_type\":\"P\",\"bbox\":[90,50,150,950],\"reading_order\":2}, ...]\n");

        String raw = rawRequest(sb.toString(), pagePng);
        if (raw.isEmpty() || raw.equals("[]") || raw.equals("{}")) return new ArrayList<>();
        try {
            return (List<Map<String, Object>>) om.readValue(raw,
                om.getTypeFactory().constructCollectionType(List.class, Map.class));
        } catch (Exception e) {
            System.err.println("  [warn] classifyPageWithExisting JSON parse failed: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    private String buildPrompt(String textPreview, Double fontSize, Double bodyFs,
            double[] bbox, double pageW, double pageH) {
        StringBuilder hint = new StringBuilder();
        if (bodyFs != null && bodyFs > 0 && fontSize != null && fontSize > 0) {
            double ratio = fontSize / bodyFs;
            hint.append(String.format(Locale.ROOT,
                "\nBody-text baseline: ~%.1fpt. This component is %.2fx the body size. " +
                "Size guide: ratio>1.8=H1, 1.4-1.8=H2, 1.2-1.4=H3/H4, ~1.0=P or H4/H6 " +
                "(use visual cues: bold short label→H6, bold intro sentence→H4, flowing text→P).",
                bodyFs, ratio));
        }
        if (bbox != null && pageW > 0 && pageH > 0) {
            double bw = Math.abs(bbox[2] - bbox[0]);
            double bh = Math.abs(bbox[3] - bbox[1]);
            double pctW = bw / pageW * 100;
            double pctH = bh / pageH * 100;
            hint.append(String.format(Locale.ROOT,
                "\nComponent occupies %.0f%% of page width × %.0f%% of page height (%.0f×%.0fpt on %.0f×%.0fpt page).",
                pctW, pctH, bw, bh, pageW, pageH));
            if (pctH < 12 && pctW > 40) {
                hint.append("\n→ Wide and short: likely a heading, caption, or thin decorative band.");
            } else if (pctH > 25 && pctW > 50) {
                hint.append("\n→ Large area: likely an image/photo, full-width banner, or a body text column.");
            }
        }
        String preview = textPreview == null ? "" : textPreview;
        if (preview.length() > 200) preview = preview.substring(0, 200);
        return "You are classifying a visual component from a PDF page for accessibility tagging.\n\n"
             + "Extracted text (may be garbled for custom-font PDFs — use the IMAGE as primary evidence): \""
             + preview.replace("\"", "\\\"") + "\"\n"
             + "Font size: " + (fontSize == null ? "unknown" : String.format(Locale.ROOT, "%.1fpt", fontSize))
             + hint.toString()
             + "\n\nReturn ONLY valid JSON:\n"
             + "{\n  \"pdf_tag\": \"H1\"|\"H2\"|\"H3\"|\"H4\"|\"H5\"|\"H6\"|\"P\"|\"LI\"|\"Figure\"|\"Artifact\"|\"TH\"|\"TD\",\n"
             + "  \"level\": 1|2|3|4|5|6|null\n}\n\n"
             + "Classification rules — judge by what you see in the rendered image:\n"
             + "- H1: DOMINANT page heading — the largest, most visually prominent text on the page or section.\n"
             + "  A newsletter/report page CAN have 1-3 H1s. Reserve for the single most prominent element.\n"
             + "- H2: secondary section heading — clearly subordinate to H1, introduces a new topic block.\n"
             + "- H3: subsection heading — bold/semibold short title that begins a subsection.\n"
             + "  ALSO: table-of-contents entries (chapter name, possibly with a page number).\n"
             + "- H4: paragraph-level heading — a bold intro phrase or statistic sentence that leads into\n"
             + "  body text; may look like a paragraph but is visually distinguished (bold, color, indent).\n"
             + "- H5: a labeled sub-section marker (e.g., 'Key Performance Indicators:').\n"
             + "- H6: a short bold data label in a metrics/KPI panel — e.g., 'Goal Attainment',\n"
             + "  'Payments', 'Percent Increase in Certified Vendors'. Small font but bold/prominent.\n"
             + "- P: flowing body/paragraph text, image captions, footnotes. NOT short bold lines.\n"
             + "- LI: a list item (bullet, number, or dash prefix visible).\n"
             + "- Figure: a photo, illustration, chart graphic, logo, icon, decorative element.\n"
             + "- Artifact: page number, running header/footer, thin decorative rule/band, watermark.\n"
             + "- TH/TD: cells inside a visible table grid.\n\n"
             + "Extra cues for newsletters/reports:\n"
             + "  • ToC page (list of chapter titles + page numbers) → each entry is H3.\n"
             + "  • Bold sentence starting a data/stats section → H4.\n"
             + "  • Short bold label above or beside a number/chart → H6.\n\n"
             + "Decision tree: visible text? → judge by prominence → H1/H2/H3/H4/H5/H6/P/LI.\n"
             + "No visible text (pure graphic)? → Figure or Artifact (if decorative only).\n"
             + "Solid color block, thin line, pattern? → Artifact.";
    }
}
