import { convertFileSrc, invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { open } from "@tauri-apps/plugin-dialog";
import { z } from "zod";

import type { AspectRatio, IngestMode } from "./schemas";

const DEFAULT_API_BASE = "http://127.0.0.1:8080";

export const HardwareStatusSchema = z.object({
  encoder: z.string(),
  codec: z.string(),
  label: z.string(),
});
export type HardwareStatus = z.infer<typeof HardwareStatusSchema>;

export const LocalVideoMetaSchema = z.object({
  path: z.string(),
  file_name: z.string(),
  file_size_bytes: z.number().nonnegative(),
  duration_ms: z.number().nonnegative(),
  width: z.number().int().positive(),
  height: z.number().int().positive(),
  video_codec: z.string(),
});
export type LocalVideoMeta = z.infer<typeof LocalVideoMetaSchema>;

export const AuthTokensSchema = z.object({
  access_token: z.string().min(1),
  refresh_token: z.string().min(1),
  expires_in_seconds: z.number().int().positive(),
  user_id: z.string(),
  tenant_id: z.string(),
  role: z.string(),
});
export type AuthTokens = z.infer<typeof AuthTokensSchema>;

export const WalletResponseSchema = z.object({
  wallet: z.object({
    balance_credits: z.number().int(),
    reserved_credits: z.number().int(),
  }),
});

export const ExportResultSchema = z.object({
  output_path: z.string(),
  encoder_used: z.string(),
  clips_rendered: z.number().int(),
  elapsed_ms: z.number().nonnegative(),
  story_summary: z.string().optional().default(""),
  part_script_markdown: z.string().optional().default(""),
  verified: z.boolean().optional().default(true),
  verification_message: z.string().optional().default(""),
});
export type ExportResult = z.infer<typeof ExportResultSchema>;

export const PendingRecapActionSchema = z.object({
  action_id: z.string(),
  action_type: z.string(),
  summary: z.string(),
  part_count: z.number().int().nullable().optional(),
  aspect_ratio: z.enum(["16:9", "9:16"]).nullable().optional(),
  resolution: z.enum(["720p", "1080p"]).nullable().optional(),
  voice_name: z.enum(["Kore", "Puck"]).nullable().optional(),
  recap_mode: z.enum(["full_part", "condensed_highlights"]).nullable().optional(),
  enable_part_badge: z.boolean().nullable().optional(),
  youtube_url: z.string().nullable().optional(),
  auto_start_export: z.boolean(),
  expires_at_unix: z.number().int(),
});
export type PendingRecapAction = z.infer<typeof PendingRecapActionSchema>;

export const AssistantResponseSchema = z.object({
  tier: z.string(),
  message: z.string(),
  domain: z.string(),
  confidence: z.number(),
  sources: z.array(z.object({ id: z.string(), title: z.string() })),
  pending_action: PendingRecapActionSchema.nullable().optional(),
  meta: z.object({
    latency_ms: z.number(),
    tokens_used: z.number().nullable().optional(),
    route_reason: z.string().optional().default(""),
    okf_score: z.number().optional().default(0),
    chunks_retrieved: z.number().int().optional().default(0),
    tools_called: z.array(z.string()).optional().default([]),
  }),
});
export type AssistantResponse = z.infer<typeof AssistantResponseSchema>;

export async function queryRecapAssistant(request: {
  query: string;
  movie_loaded: boolean;
  movie_duration_ms: number;
  current_part_count: number;
  output_folder?: string | null;
  movie_title?: string | null;
}): Promise<AssistantResponse> {
  if (!isTauriRuntime()) {
    return {
      tier: "okf",
      message: "Desktop app ထဲမှာ AI Assistant အပြည့်အစုံ အလုပ်လုပ်ပါတယ်။",
      domain: "onboarding",
      confidence: 0.9,
      sources: [],
      pending_action: null,
      meta: {
        latency_ms: 1,
        tokens_used: 0,
        route_reason: "browser_stub",
        okf_score: 0.9,
        chunks_retrieved: 0,
        tools_called: [],
      },
    };
  }
  const raw: unknown = await invoke("desktop_assistant_query", { request });
  return AssistantResponseSchema.parse(raw);
}

export function isTauriRuntime(): boolean {
  return typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;
}

export async function detectHardwareEncoder(): Promise<HardwareStatus> {
  if (!isTauriRuntime()) {
    return {
      encoder: "h264_videotoolbox",
      codec: "h264_videotoolbox",
      label: "Apple VideoToolbox (GPU)",
    };
  }
  const raw: unknown = await invoke("desktop_detect_encoder");
  return HardwareStatusSchema.parse(raw);
}

export async function pickLocalMovieFile(): Promise<string | null> {
  if (!isTauriRuntime()) {
    return null;
  }
  const selected = await open({
    multiple: false,
    directory: false,
    title: "Select 4K / HD Movie File",
    filters: [
      {
        name: "Video Files",
        extensions: ["mkv", "mp4", "mov", "avi", "webm", "m4v"],
      },
    ],
  });
  if (typeof selected === "string") {
    return selected;
  }
  if (Array.isArray(selected) && typeof selected[0] === "string") {
    return selected[0];
  }
  return null;
}

export async function pickOutputFolder(): Promise<string | null> {
  if (!isTauriRuntime()) {
    return null;
  }
  const selected = await open({
    multiple: false,
    directory: true,
    title: "Choose Export Folder",
  });
  if (typeof selected === "string") {
    return selected;
  }
  if (Array.isArray(selected) && typeof selected[0] === "string") {
    return selected[0];
  }
  return null;
}

export async function cancelLocalExport(): Promise<boolean> {
  if (!isTauriRuntime()) return false;
  const res: unknown = await invoke("desktop_cancel_export");
  return res === true;
}

export async function openOutputFolder(folderPath: string): Promise<void> {
  if (!isTauriRuntime() || !folderPath) return;
  await invoke("desktop_open_folder", { folderPath });
}

export async function writeMasterRecapScript(outputPath: string, content: string): Promise<void> {
  if (!isTauriRuntime() || !outputPath || !content.trim()) return;
  await invoke("desktop_write_master_script", { outputPath, content });
}

export const ExportCheckpointSchema = z.object({
  movie_title: z.string(),
  part_count: z.number().int().positive(),
  aspect_ratio: z.string(),
  resolution: z.string(),
  completed_part_indices: z.array(z.number().int().positive()),
  rolling_story_summary: z.string().optional().default(""),
  script_sections: z.array(z.string()).optional().default([]),
  updated_at_unix: z.number().int().nonnegative().optional().default(0),
});
export type ExportCheckpoint = z.infer<typeof ExportCheckpointSchema>;

export async function saveExportCheckpoint(
  path: string,
  checkpoint: ExportCheckpoint,
): Promise<void> {
  if (!isTauriRuntime() || !path) return;
  await invoke("desktop_save_checkpoint", { path, checkpoint });
}

export async function loadExportCheckpoint(path: string): Promise<ExportCheckpoint | null> {
  if (!isTauriRuntime() || !path) return null;
  const raw: unknown = await invoke("desktop_load_checkpoint", { path });
  if (raw === null || raw === undefined) return null;
  return ExportCheckpointSchema.parse(raw);
}

export async function clearExportCheckpoint(path: string): Promise<void> {
  if (!isTauriRuntime() || !path) return;
  await invoke("desktop_clear_checkpoint", { path });
}

export async function saveSecureApiKey(apiKey: string): Promise<void> {
  if (!isTauriRuntime()) return;
  await invoke("desktop_save_api_key", { apiKey });
}

export async function loadSecureApiKey(): Promise<string | null> {
  if (!isTauriRuntime()) return null;
  const raw: unknown = await invoke("desktop_load_api_key");
  return typeof raw === "string" && raw.length > 0 ? raw : null;
}

export const ExportStageEventSchema = z.object({
  part_index: z.number().int().positive(),
  part_count: z.number().int().positive(),
  stage: z.string(),
  detail: z.string(),
  percent: z.number().min(0).max(100),
});
export type ExportStageEvent = z.infer<typeof ExportStageEventSchema>;

export const YoutubeDownloadProgressSchema = z.object({
  stage: z.string(),
  percent: z.number().min(0).max(100),
  detail: z.string(),
});
export type YoutubeDownloadProgress = z.infer<typeof YoutubeDownloadProgressSchema>;

export const YoutubeDownloadResultSchema = z.object({
  metadata: LocalVideoMetaSchema,
  video_id: z.string().min(1),
  subtitle_path: z.string().nullable().optional(),
});
export type YoutubeDownloadResult = z.infer<typeof YoutubeDownloadResultSchema>;

export async function downloadYoutubeVideo(params: {
  url: string;
  outputDir?: string | null;
  maxHeight?: number;
}): Promise<YoutubeDownloadResult> {
  const raw: unknown = await invoke("desktop_download_youtube", {
    url: params.url,
    outputDir: params.outputDir || null,
    maxHeight: params.maxHeight ?? 1080,
  });
  return YoutubeDownloadResultSchema.parse(raw);
}

export async function subscribeYoutubeProgress(
  handler: (ev: YoutubeDownloadProgress) => void,
): Promise<() => void> {
  if (!isTauriRuntime()) return () => undefined;
  const unlisten = await listen<unknown>("recap-youtube-progress", (event) => {
    const parsed = YoutubeDownloadProgressSchema.safeParse(event.payload);
    if (parsed.success) {
      handler(parsed.data);
    }
  });
  return unlisten;
}

export async function subscribeExportProgress(
  handler: (ev: ExportStageEvent) => void,
): Promise<() => void> {
  if (!isTauriRuntime()) return () => undefined;
  const unlisten = await listen<unknown>("recap-export-progress", (event) => {
    const parsed = ExportStageEventSchema.safeParse(event.payload);
    if (parsed.success) {
      handler(parsed.data);
    }
  });
  return unlisten;
}

export async function probeLocalMovie(path: string): Promise<LocalVideoMeta> {
  const raw: unknown = await invoke("desktop_probe_local_video", { inputPath: path });
  return LocalVideoMetaSchema.parse(raw);
}

export function toPlayableVideoUrl(localPath: string): string {
  if (!localPath || !isTauriRuntime()) {
    return "";
  }
  return convertFileSrc(localPath);
}

export async function runLocalVirtualExport(params: {
  inputPath: string;
  outputPath: string;
  aspectRatio: AspectRatio;
  requestJson: string;
}): Promise<ExportResult> {
  const raw: unknown = await invoke("desktop_run_virtual_export", params);
  return ExportResultSchema.parse(raw);
}

export type ExportResolution = "720p" | "1080p";
export const RecapModeSchema = z.enum(["full_part", "condensed_highlights"]);
export type RecapMode = z.infer<typeof RecapModeSchema>;

export interface AiBurmeseRecapParams {
  gemini_api_key: string;
  input_path: string;
  output_path: string;
  movie_title: string;
  total_source_duration_ms: number;
  part_index: number;
  part_count: number;
  part_start_ms: number;
  part_end_ms: number;
  aspect_ratio: AspectRatio;
  resolution: ExportResolution;
  recap_mode?: RecapMode;
  voice_name: string;
  copyright_config: {
    max_clip_ms: number;
    alternate_horizontal_flip: boolean;
    zoom_factor: number;
    brightness_shift: number;
    source_audio_gain_db: number;
  };
  previous_story_summary?: string | null;
  enable_part_badge?: boolean;
  enable_keyframe_grounding?: boolean;
}

export async function runFullPartExport(params: {
  inputPath: string;
  outputPath: string;
  partStartMs: number;
  partEndMs: number;
  aspectRatio: AspectRatio;
  resolution: ExportResolution;
  horizontalFlip: boolean;
}): Promise<ExportResult> {
  const raw: unknown = await invoke("desktop_run_full_part_export", params);
  return ExportResultSchema.parse(raw);
}

export async function runAiBurmeseRecapPart(
  request: AiBurmeseRecapParams,
): Promise<ExportResult> {
  const raw: unknown = await invoke("desktop_run_ai_burmese_recap", { request });
  return ExportResultSchema.parse(raw);
}

export class BackendClient {
  private readonly baseUrl: string;

  constructor(baseUrl = DEFAULT_API_BASE) {
    this.baseUrl = baseUrl.replace(/\/+$/, "");
  }

  async login(email: string, password: string): Promise<AuthTokens> {
    const res = await fetch(`${this.baseUrl}/v1/auth/login`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        email,
        password,
        device_id: "desktop-studio",
        platform: "macos",
      }),
    });
    if (!res.ok) {
      throw new Error(`Sign-in failed (${res.status})`);
    }
    const raw: unknown = await res.json();
    return AuthTokensSchema.parse(raw);
  }

  async getWalletBalance(accessToken: string): Promise<{ balance: number; reserved: number }> {
    const res = await fetch(`${this.baseUrl}/v1/workspaces/current/wallet`, {
      headers: { Authorization: `Bearer ${accessToken}` },
    });
    if (!res.ok) {
      throw new Error(`Wallet fetch failed (${res.status})`);
    }
    const raw: unknown = await res.json();
    const parsed = WalletResponseSchema.parse(raw);
    return {
      balance: parsed.wallet.balance_credits,
      reserved: parsed.wallet.reserved_credits,
    };
  }

  async createRecapJob(
    accessToken: string,
    payload: {
      project_id: string;
      ingest_mode: IngestMode;
      proxy_object_key: string;
      language: "my" | "en";
      style_preset: string;
      source_duration_ms: number;
    },
    idempotencyKey: string,
  ): Promise<{ jobId: string; sseUrl: string }> {
    const res = await fetch(`${this.baseUrl}/v1/jobs`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${accessToken}`,
        "Idempotency-Key": idempotencyKey,
      },
      body: JSON.stringify(payload),
    });
    if (!res.ok) {
      throw new Error(`Job creation failed (${res.status})`);
    }
    const raw: unknown = await res.json();
    const parsed = z
      .object({
        job: z.object({ id: z.string() }),
        sse_url: z.string(),
      })
      .parse(raw);
    return { jobId: parsed.job.id, sseUrl: `${this.baseUrl}${parsed.sse_url}` };
  }

  async listPendingPayments(accessToken: string): Promise<PendingPayment[]> {
    const res = await fetch(`${this.baseUrl}/v1/admin/payments`, {
      headers: { Authorization: `Bearer ${accessToken}` },
    });
    if (!res.ok) {
      throw new Error(`Admin payment queue failed (${res.status})`);
    }
    const raw: unknown = await res.json();
    const parsed = z.object({ payments: z.array(PendingPaymentSchema).nullable() }).parse(raw);
    return parsed.payments ?? [];
  }

  async decidePayment(
    accessToken: string,
    paymentId: string,
    approve: boolean,
    note: string,
  ): Promise<void> {
    const res = await fetch(`${this.baseUrl}/v1/admin/payments/${paymentId}/decision`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${accessToken}`,
      },
      body: JSON.stringify({ approve, note }),
    });
    if (!res.ok) {
      throw new Error(`Payment decision failed (${res.status})`);
    }
  }
}

export const PendingPaymentSchema = z.object({
  id: z.string(),
  tenant_id: z.string(),
  payment_method: z.string(),
  amount_minor: z.number().int(),
  currency: z.string(),
  slip_object_key: z.string(),
  grant_credits: z.number().int(),
  status: z.string(),
});
export type PendingPayment = z.infer<typeof PendingPaymentSchema>;
