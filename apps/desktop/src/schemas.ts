import { z } from "zod";

export const AspectRatioSchema = z.enum(["16:9", "9:16"]);
export type AspectRatio = z.infer<typeof AspectRatioSchema>;

export const IngestModeSchema = z.enum(["srt_audio", "visual_proxy"]);
export type IngestMode = z.infer<typeof IngestModeSchema>;

export const StylePresetSchema = z.enum([
  "dramatic_my",
  "suspense_my",
  "comedy_my",
  "editorial_en",
]);
export type StylePreset = z.infer<typeof StylePresetSchema>;

export const SegmentSchema = z.object({
  sequenceIndex: z.number().int().positive(),
  sourceStartMs: z.number().int().nonnegative(),
  sourceEndMs: z.number().int().positive(),
  ttsDurationMs: z.number().int().positive(),
  narrationText: z.string().min(1),
  emotionTone: z.string().min(1),
});
export type RecapSegment = z.infer<typeof SegmentSchema>;

export const ProjectStateSchema = z.object({
  title: z.string().min(1),
  sourceFileName: z.string(),
  sourceFileSizeGb: z.number().positive(),
  sourceDurationMs: z.number().int().positive(),
  sourceResolution: z.string().min(1),
  ingestMode: IngestModeSchema,
  aspectRatio: AspectRatioSchema,
  stylePreset: StylePresetSchema,
  maxClipMs: z.number().int().min(1500).max(10000),
  alternateHorizontalFlip: z.boolean(),
  zoomFactor: z.number().min(1).max(1.25),
  muteOriginalAudio: z.boolean(),
  segments: z.array(SegmentSchema).min(1),
});
export type ProjectState = z.infer<typeof ProjectStateSchema>;

export function formatTimecode(ms: number): string {
  const safe = Number.isFinite(ms) ? Math.max(0, Math.floor(ms)) : 0;
  const h = Math.floor(safe / 3_600_000);
  const m = Math.floor((safe % 3_600_000) / 60_000);
  const s = Math.floor((safe % 60_000) / 1_000);
  const rem = safe % 1_000;
  return `${String(h).padStart(2, "0")}:${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}.${String(rem).padStart(3, "0")}`;
}

export function estimateCreditCost(mode: IngestMode, durationMs: number): number {
  const safeMs = Number.isFinite(durationMs) ? Math.max(0, durationMs) : 0;
  const mins = Math.ceil(safeMs / 60_000);
  if (mode === "srt_audio") {
    return Math.max(5, Math.ceil(mins / 5));
  }
  return Math.max(10, Math.ceil(mins / 2));
}

export function formatHumanDuration(ms: number): string {
  const safeMs = Number.isFinite(ms) ? Math.max(0, ms) : 0;
  const totalSec = Math.round(safeMs / 1000);
  const hours = Math.floor(totalSec / 3600);
  const mins = Math.floor((totalSec % 3600) / 60);
  const secs = totalSec % 60;
  if (hours > 0) {
    return `${hours} hr ${mins} min`;
  }
  if (mins > 0) {
    return `${mins} min ${secs} sec`;
  }
  return `${secs} sec`;
}

export interface VirtualPart {
  partIndex: number;
  startMs: number;
  endMs: number;
  durationMs: number;
  estimatedRecapMins: number;
}

/**
 * `movie-recap-burmese` Auto-Split Rule:
 * - < 3 min -> 1 part
 * - 3..15 min -> ~60..120s parts (2..5 parts)
 * - 15..45 min -> ~120..180s parts (5..15 parts)
 * - > 45 min -> ~180..300s parts (5..12 parts, user can still override 1..50)
 */
export function recommendPartCount(totalDurationMs: number): number {
  const safeMs = Number.isFinite(totalDurationMs) ? Math.max(0, totalDurationMs) : 0;
  const mins = safeMs / 60_000;
  if (mins < 3) return 1;
  if (mins <= 15) return Math.max(2, Math.min(5, Math.round(mins / 2)));
  if (mins <= 45) return Math.max(5, Math.min(15, Math.round(mins / 2.5)));
  return Math.max(5, Math.min(12, Math.round(mins / 15)));
}

export function sanitizeMovieSlug(title: string): string {
  return title.replace(/[/\\:*?"<>|]/g, "_").trim() || "recap";
}

export function checkpointPathFor(targetDir: string, movieTitle: string): string {
  const slug = sanitizeMovieSlug(movieTitle);
  const cleanDir = targetDir.replace(/[/\\]+$/, "");
  return `${cleanDir}/.${slug}_recap_checkpoint.json`;
}

export function remainingPartsFromCheckpoint(
  parts: VirtualPart[],
  completedPartIndices: readonly number[],
): VirtualPart[] {
  const done = new Set(completedPartIndices);
  return parts.filter((p) => !done.has(p.partIndex));
}

export function buildVirtualParts(totalDurationMs: number, partCount: number): VirtualPart[] {
  const rawParts = Number.isFinite(partCount) ? Math.floor(partCount) : 1;
  const safeParts = Math.max(1, Math.min(50, rawParts));
  const rawDuration = Number.isFinite(totalDurationMs) ? totalDurationMs : 1000;
  const safeDuration = Math.max(1000, rawDuration);
  const sliceMs = Math.floor(safeDuration / safeParts);

  return Array.from({ length: safeParts }, (_, idx) => {
    const startMs = idx * sliceMs;
    const endMs = idx === safeParts - 1 ? safeDuration : (idx + 1) * sliceMs;
    const durationMs = Math.max(1000, endMs - startMs);
    const estimatedRecapMins = Math.max(1, Math.round(durationMs / 60_000 / 12));
    return {
      partIndex: idx + 1,
      startMs,
      endMs,
      durationMs,
      estimatedRecapMins,
    };
  });
}

/**
 * Generates guaranteed in-bounds virtual segments scaled to any movie/part window
 * (works for 15-second test clips up to 5-hour 4K movies without ever overflowing duration).
 */
export function generateInBoundsSegments(
  partStartMs: number,
  partEndMs: number,
  totalDurationMs: number,
  partIndex: number,
): RecapSegment[] {
  const safeTotal = Math.max(2000, totalDurationMs);
  const start = Math.max(0, Math.min(partStartMs, safeTotal - 1000));
  const end = Math.max(start + 1000, Math.min(partEndMs, safeTotal));
  const span = end - start;

  const segCount = span >= 30_000 ? 3 : span >= 10_000 ? 2 : 1;
  const step = Math.floor(span / segCount);

  const templates = [
    `Part ${partIndex} အစပိုင်းမှာပဲ အဓိကဇာတ်ကောင်ရဲ့ အရေးကြီးဆုံး အလှည့်အပြောင်းကို စတင်မြင်တွေ့ရပါတယ်။`,
    `အဲဒီနောက်မှာတော့ မထင်မှတ်ထားတဲ့ အဖြစ်အပျက်တစ်ခုက ဇာတ်လမ်းတစ်ခုလုံးကို ပြောင်းလဲသွားစေပါတယ်။`,
    `Part ${partIndex} ရဲ့ အဆုံးသတ်အခန်းမှာတော့ စိတ်လှုပ်ရှားစရာ လျှို့ဝှက်ချက်တစ်ခု ပေါ်ထွက်လာခဲ့ပါတယ်။`,
  ];

  return Array.from({ length: segCount }, (_, idx) => {
    const segStart = start + idx * step;
    const maxClipLen = Math.min(12_000, Math.max(1_500, Math.floor(step * 0.6)));
    const segEnd = Math.min(end, segStart + maxClipLen);
    const clipDur = Math.max(1_500, segEnd - segStart);
    return {
      sequenceIndex: idx + 1,
      sourceStartMs: segStart,
      sourceEndMs: Math.min(safeTotal, segStart + clipDur),
      ttsDurationMs: clipDur,
      narrationText: templates[idx] ?? templates[0] ?? "Recap narration segment",
      emotionTone: idx === 0 ? "suspense" : idx === 1 ? "tension" : "dramatic",
    };
  });
}

/**
 * Builds the exact snake_case `BuildRenderPlanRequest` JSON contract consumed by Rust `recap-core`.
 */
export function buildRecapCoreRequestJson(project: ProjectState): string {
  const language = project.stylePreset === "editorial_en" ? "en" : "my";
  const payload = {
    edl: {
      schema_version: "1.0",
      language,
      title: project.title,
      total_source_duration_ms: project.sourceDurationMs,
      segments: project.segments.map((seg) => ({
        sequence_index: seg.sequenceIndex,
        source_start_ms: seg.sourceStartMs,
        source_end_ms: seg.sourceEndMs,
        narration_text: seg.narrationText,
        emotion_tone: seg.emotionTone,
        scene_summary: `Segment #${seg.sequenceIndex}`,
      })),
    },
    tts_timings: project.segments.map((seg) => ({
      sequence_index: seg.sequenceIndex,
      tts_duration_ms: seg.ttsDurationMs,
      audio_ref: `seg_${String(seg.sequenceIndex).padStart(4, "0")}.aac`,
    })),
    bounds_policy: "clamp_end",
    copyright_config: {
      max_clip_ms: project.maxClipMs,
      alternate_horizontal_flip: project.alternateHorizontalFlip,
      zoom_factor: project.zoomFactor,
      brightness_shift: 0.02,
      source_audio_gain_db: project.muteOriginalAudio ? -100.0 : -24.0,
    },
    subtitle_config: {
      format: "ass",
      aspect_ratio: project.aspectRatio,
      font_name: "Noto Sans Myanmar",
      font_size: project.aspectRatio === "9:16" ? 52 : 56,
      max_graphemes_per_line: project.aspectRatio === "9:16" ? 26 : 36,
    },
  };
  return JSON.stringify(payload);
}
