import { describe, expect, it } from "vitest";

import {
  ExportCheckpointSchema,
  ExportResultSchema,
  ExportStageEventSchema,
  RecapModeSchema,
  YoutubeDownloadProgressSchema,
  YoutubeDownloadResultSchema,
  loadExportCheckpoint,
  loadSecureApiKey,
  saveSecureApiKey,
  subscribeExportProgress,
} from "./api";

describe("api — P0/P1 Zod Boundary Validation & Non-Tauri Safety", () => {
  it("validates ExportStageEventSchema boundaries strictly (0..100 percent, positive part indices)", () => {
    const ok = ExportStageEventSchema.safeParse({
      part_index: 2,
      part_count: 10,
      stage: "Gemini Script",
      detail: "Writing Burmese narration (Chunk 1)",
      percent: 36,
    });
    expect(ok.success).toBe(true);

    expect(
      ExportStageEventSchema.safeParse({
        part_index: 0,
        part_count: 10,
        stage: "TTS",
        detail: "bad",
        percent: 50,
      }).success,
    ).toBe(false);

    expect(
      ExportStageEventSchema.safeParse({
        part_index: 1,
        part_count: 10,
        stage: "TTS",
        detail: "overflow",
        percent: 105,
      }).success,
    ).toBe(false);
  });

  it("validates ExportCheckpointSchema and applies defaults cleanly", () => {
    const parsed = ExportCheckpointSchema.parse({
      movie_title: "2012",
      part_count: 10,
      aspect_ratio: "9:16",
      resolution: "720p",
      completed_part_indices: [1, 2],
    });
    expect(parsed.rolling_story_summary).toBe("");
    expect(parsed.script_sections).toEqual([]);

    expect(
      ExportCheckpointSchema.safeParse({
        movie_title: "2012",
        part_count: 0,
        aspect_ratio: "9:16",
        resolution: "720p",
        completed_part_indices: [],
      }).success,
    ).toBe(false);
  });

  it("validates ExportResultSchema with verification and script metadata", () => {
    const res = ExportResultSchema.parse({
      output_path: "/Users/it/Public/movies/2012_part_01.mp4",
      encoder_used: "Apple VideoToolbox (GPU)",
      clips_rendered: 12,
      elapsed_ms: 4200,
      story_summary: "Part 1 summary",
      part_script_markdown: "## Part 1",
      verified: true,
      verification_message: "Verified 720x1280 (900.0s, with audio)",
    });
    expect(res.verified).toBe(true);
    expect(res.part_script_markdown).toBe("## Part 1");

    expect(RecapModeSchema.safeParse("full_part").success).toBe(true);
    expect(RecapModeSchema.safeParse("condensed_highlights").success).toBe(true);
    expect(RecapModeSchema.safeParse("invalid_mode").success).toBe(false);

    expect(
      YoutubeDownloadProgressSchema.safeParse({
        stage: "Downloading",
        percent: 55,
        detail: "55%",
      }).success,
    ).toBe(true);
    expect(
      YoutubeDownloadResultSchema.safeParse({
        video_id: "dQw4w9WgXcQ",
        subtitle_path: "/tmp/yt_dQw4w9WgXcQ.en.srt",
        metadata: {
          path: "/tmp/yt_dQw4w9WgXcQ.mp4",
          file_name: "yt_dQw4w9WgXcQ.mp4",
          file_size_bytes: 12000000,
          duration_ms: 212000,
          width: 1920,
          height: 1080,
          video_codec: "h264",
        },
      }).success,
    ).toBe(true);
  });

  it("degrades Keychain, Checkpoint, and Progress IPC calls safely outside Tauri runtime", async () => {
    await expect(saveSecureApiKey("AIzaTest12345678901234567890")).resolves.toBeUndefined();
    await expect(loadSecureApiKey()).resolves.toBeNull();
    await expect(loadExportCheckpoint("/tmp/ck.json")).resolves.toBeNull();
    const unsub = await subscribeExportProgress(() => undefined);
    expect(typeof unsub).toBe("function");
    unsub();
  });
});
