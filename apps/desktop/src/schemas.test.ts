import { describe, expect, it } from "vitest";
import {
  ProjectStateSchema,
  buildRecapCoreRequestJson,
  buildVirtualParts,
  checkpointPathFor,
  estimateCreditCost,
  formatHumanDuration,
  formatTimecode,
  generateInBoundsSegments,
  recommendPartCount,
  remainingPartsFromCheckpoint,
  sanitizeMovieSlug,
} from "./schemas";

describe("schemas — Unit & Boundary Validation", () => {
  it("formats timecodes safely across 0, negative, NaN, and multi-hour 4K boundaries", () => {
    expect(formatTimecode(0)).toBe("00:00:00.000");
    expect(formatTimecode(-5000)).toBe("00:00:00.000");
    expect(formatTimecode(Number.NaN)).toBe("00:00:00.000");
    expect(formatTimecode(Number.POSITIVE_INFINITY)).toBe("00:00:00.000");
    expect(formatTimecode(3_661_005)).toBe("01:01:01.005");
  });

  it("formats human duration cleanly for seconds, minutes, hours, and invalid inputs", () => {
    expect(formatHumanDuration(0)).toBe("0 sec");
    expect(formatHumanDuration(-100)).toBe("0 sec");
    expect(formatHumanDuration(Number.NaN)).toBe("0 sec");
    expect(formatHumanDuration(45_000)).toBe("45 sec");
    expect(formatHumanDuration(125_000)).toBe("2 min 5 sec");
    expect(formatHumanDuration(9_420_000)).toBe("2 hr 37 min");
  });

  it("estimates credit cost with minimum floor and handles invalid duration", () => {
    expect(estimateCreditCost("srt_audio", 0)).toBe(5);
    expect(estimateCreditCost("srt_audio", Number.NaN)).toBe(5);
    expect(estimateCreditCost("srt_audio", 7_200_000)).toBe(24);
    expect(estimateCreditCost("visual_proxy", 0)).toBe(10);
    expect(estimateCreditCost("visual_proxy", 7_200_000)).toBe(60);
  });

  it("builds virtual parts with exact full coverage and clamps out-of-range / NaN inputs", () => {
    // 2 hr 37 min 50 sec (9,470,000 ms) split into 10 parts => ~15m 47s each, exact end coverage
    const parts = buildVirtualParts(9_470_000, 10);
    expect(parts).toHaveLength(10);
    expect(parts[0]?.startMs).toBe(0);
    expect(parts[9]?.endMs).toBe(9_470_000);
    expect(parts[0]?.durationMs).toBe(947_000);

    // Boundary clamps: 0, negative, >50, NaN
    expect(buildVirtualParts(60_000, 0)).toHaveLength(1);
    expect(buildVirtualParts(60_000, -5)).toHaveLength(1);
    expect(buildVirtualParts(60_000, Number.NaN)).toHaveLength(1);
    expect(buildVirtualParts(60_000, 999)).toHaveLength(50);
  });

  it("recommends part counts following the movie-recap-burmese Auto-Split Rule", () => {
    expect(recommendPartCount(0)).toBe(1);
    expect(recommendPartCount(Number.NaN)).toBe(1);
    expect(recommendPartCount(120_000)).toBe(1); // < 3 min
    expect(recommendPartCount(600_000)).toBe(5); // 10 min -> 2..5 parts
    expect(recommendPartCount(1_800_000)).toBe(12); // 30 min -> 5..15 parts
    expect(recommendPartCount(9_420_000)).toBe(10); // 157 min full movie -> 5..12 parts
  });

  it("builds safe checkpoint paths and filters already completed parts on resume", () => {
    expect(sanitizeMovieSlug("2012: Director's Cut / 4K")).toBe("2012_ Director's Cut _ 4K");
    expect(checkpointPathFor("/Users/it/Public/movies/", "2012")).toBe(
      "/Users/it/Public/movies/.2012_recap_checkpoint.json",
    );
    const parts = buildVirtualParts(600_000, 5);
    const remaining = remainingPartsFromCheckpoint(parts, [1, 2, 3]);
    expect(remaining.map((p) => p.partIndex)).toEqual([4, 5]);
  });

  it("generates strictly in-bounds Burmese segments for short clips and 5-hour movies", () => {
    const shortSegs = generateInBoundsSegments(0, 8_000, 8_000, 1);
    expect(shortSegs).toHaveLength(1);
    expect(shortSegs[0]?.sourceEndMs).toBeLessThanOrEqual(8_000);

    const longSegs = generateInBoundsSegments(0, 900_000, 18_000_000, 1);
    expect(longSegs).toHaveLength(3);
    for (const seg of longSegs) {
      expect(seg.sourceStartMs).toBeGreaterThanOrEqual(0);
      expect(seg.sourceEndMs).toBeLessThanOrEqual(900_000);
      expect(seg.narrationText.length).toBeGreaterThan(0);
    }
  });

  it("validates ProjectStateSchema and serializes snake_case Rust FFI contract", () => {
    const valid = ProjectStateSchema.safeParse({
      title: "2012 Myanmar Recap",
      sourceFileName: "2012.mp4",
      sourceFileSizeGb: 2.84,
      sourceDurationMs: 9_420_000,
      sourceResolution: "1920x816",
      ingestMode: "srt_audio",
      aspectRatio: "9:16",
      stylePreset: "dramatic_my",
      maxClipMs: 3800,
      alternateHorizontalFlip: true,
      zoomFactor: 1.04,
      muteOriginalAudio: true,
      segments: generateInBoundsSegments(0, 60_000, 9_420_000, 1),
    });
    expect(valid.success).toBe(true);
    if (!valid.success) return;

    const json = JSON.parse(buildRecapCoreRequestJson(valid.data)) as {
      edl: { language: string; total_source_duration_ms: number };
      copyright_config: { source_audio_gain_db: number };
      subtitle_config: { aspect_ratio: string };
    };
    expect(json.edl.language).toBe("my");
    expect(json.edl.total_source_duration_ms).toBe(9_420_000);
    expect(json.copyright_config.source_audio_gain_db).toBe(-100);
    expect(json.subtitle_config.aspect_ratio).toBe("9:16");

    // Boundary rejection: maxClipMs < 1500 and empty segments
    const invalid = ProjectStateSchema.safeParse({
      ...valid.data,
      maxClipMs: 500,
      segments: [],
    });
    expect(invalid.success).toBe(false);
  });
});
