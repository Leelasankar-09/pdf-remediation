package com.accessibility;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

import com.accessibility.PipelineModels.PipelinePaths;

/**
 * Remediator — in-place PDF accessibility remediation using iText 8.
 *
 * Orchestrates the six pipeline stages. Each stage is implemented in its own
 * class (Stage1Inspect, Stage2Ocr, Stage2Analyze, Stage3Inject, Stage4AltText,
 * Stage5Metadata, Stage6Compliance).
 *
 * Usage:
 *   mvn -q exec:java -Dexec.args="&lt;input.pdf&gt; [--untag]"
 */
public class Remediator {

    static final String GEMINI_API_KEY_DEFAULT = "AQ.Ab8RN6KOZYikrC12zLX6CwJRfS22xD82Pir3lGA4kk92nF0GQA";

    static String resolveApiKey() {
        String k = System.getenv("GEMINI_API_KEY");
        return (k != null && !k.isBlank()) ? k : GEMINI_API_KEY_DEFAULT;
    }

    // ========================================================================
    // Entry point
    // ========================================================================

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: Remediator <input.pdf> [--untag]");
            System.exit(1);
        }
        // --untag: strip all existing tags first, then run full pipeline on the clean file
        if (args.length >= 2 && "--untag".equals(args[1])) {
            Path src = Paths.get(args[0]).toAbsolutePath();
            String stem = src.getFileName().toString().replaceFirst("\\.pdf$", "");
            Path untagged = src.getParent().resolve(stem + "_untagged.pdf");
            System.out.println("[Untag] Stripping tags from " + src.getFileName());
            com.accessibility.Evaluator.untagPdf(src, untagged);
            System.out.println("[Untag] Saved: " + untagged);
            main(new String[]{untagged.toString()});
            return;
        }
        PipelinePaths paths = new PipelinePaths(args[0]);
        paths.ensureDirs();
        System.out.println("Input PDF:  " + paths.inputPdf);
        System.out.println("Output dir: " + paths.outputDir);

        // Optional: run only a subset of stages, e.g. "input.pdf 6" or "input.pdf 5 6".
        java.util.Set<Integer> only = new java.util.HashSet<>();
        for (int i = 1; i < args.length; i++) {
            try { only.add(Integer.parseInt(args[i])); } catch (NumberFormatException ignored) {}
        }
        boolean stageSubset = !only.isEmpty();
        if (stageSubset) System.out.println("Running stages only: " + only);

        if (!stageSubset || only.contains(1)) Stage1Inspect.stage1Inspect(paths);

        boolean isScanned = readIsScanned(paths.inspectionJson);
        boolean isTagged  = readIsTagged(paths.inspectionJson);
        String apiKey = resolveApiKey();

        if (isScanned) {
            if (!stageSubset || only.contains(2)) {
                if (apiKey != null && !apiKey.isBlank()) {
                    Stage2Ocr.stage2Ocr(paths, apiKey);
                } else {
                    System.out.println("  [WARN] Scanned PDF but no GEMINI_API_KEY — skipping OCR");
                    Files.copy(paths.inputPdf, paths.altEnrichedPdf,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } else {
            if (!stageSubset || only.contains(2)) Stage2Analyze.stage2Analyze(paths);
            if (!stageSubset || only.contains(3)) Stage3Inject.stage3Inject(paths);
            if (!stageSubset || only.contains(4)) Stage4AltText.stage4AltText(paths);
        }
        if (!stageSubset || only.contains(5)) Stage5Metadata.stage5Metadata(paths);
        if (!stageSubset || only.contains(6)) Stage6Compliance.stage6Compliance(paths);
        System.out.println("\n[ALL DONE]");
    }

    // ========================================================================
    // JSON helpers (used by main to read inspection results)
    // ========================================================================

    static boolean readIsScanned(Path inspJson) {
        try {
            Map<?,?> m = new ObjectMapper().readValue(inspJson.toFile(), Map.class);
            return Boolean.TRUE.equals(m.get("isScanned"));
        } catch (Exception e) { return false; }
    }

    static boolean readIsTagged(Path inspJson) {
        try {
            Map<?,?> m = new ObjectMapper().readValue(inspJson.toFile(), Map.class);
            return Boolean.TRUE.equals(m.get("tagged"));
        } catch (Exception e) { return false; }
    }
}
