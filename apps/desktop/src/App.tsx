import { useEffect, useMemo, useRef, useState } from "react";
import {
  AlertCircle,
  ArrowLeft,
  Check,
  Download,
  ExternalLink,
  Film,
  FolderOpen,
  Link2,
  MessageSquare,
  Moon,
  Pause,
  Play,
  Plus,
  SlidersHorizontal,
  Square,
  Subtitles,
  Sun,
  Trash2,
} from "lucide-react";

import {
  cancelLocalExport,
  clearExportCheckpoint,
  detectHardwareEncoder,
  downloadYoutubeVideo,
  isTauriRuntime,
  loadExportCheckpoint,
  loadSecureApiKey,
  openOutputFolder,
  pickLocalMovieFile,
  pickOutputFolder,
  probeLocalMovie,
  runAiBurmeseRecapPart,
  runFullPartExport,
  runLocalVirtualExport,
  saveExportCheckpoint,
  saveSecureApiKey,
  subscribeExportProgress,
  subscribeYoutubeProgress,
  toPlayableVideoUrl,
  writeMasterRecapScript,
  type ExportCheckpoint,
  type ExportResolution,
  type HardwareStatus,
  type PendingRecapAction,
  type RecapMode,
} from "./api";
import { AssistantDrawer } from "./components/AssistantDrawer";
import { StudioSwitch } from "./components/StudioSwitch";
import { TimelinePanel } from "./components/TimelinePanel";
import {
  ProjectStateSchema,
  buildRecapCoreRequestJson,
  buildVirtualParts,
  checkpointPathFor,
  formatHumanDuration,
  formatTimecode,
  generateInBoundsSegments,
  recommendPartCount,
  remainingPartsFromCheckpoint,
  sanitizeMovieSlug,
  type AspectRatio,
  type ProjectState,
} from "./schemas";

const EMPTY_PROJECT: ProjectState = ProjectStateSchema.parse({
  title: "Untitled Movie",
  sourceFileName: "No file selected",
  sourceFileSizeGb: 0.01,
  sourceDurationMs: 7_200_000,
  sourceResolution: "3840x2160",
  ingestMode: "srt_audio",
  aspectRatio: "9:16",
  stylePreset: "dramatic_my",
  maxClipMs: 4000,
  alternateHorizontalFlip: true,
  zoomFactor: 1.04,
  muteOriginalAudio: true,
  segments: [
    {
      sequenceIndex: 1,
      sourceStartMs: 0,
      sourceEndMs: 12_000,
      ttsDurationMs: 12_000,
      narrationText: "ဇာတ်လမ်းအစပိုင်း အကျဉ်းချုပ်။",
      emotionTone: "dramatic",
    },
  ],
});

const QUICK_PARTS = [2, 5, 10, 20, 30] as const;

export function App() {
  const [darkMode, setDarkMode] = useState(true);
  const [customMode, setCustomMode] = useState(false);
  const [assistantOpen, setAssistantOpen] = useState(false);

  const [hasMovie, setHasMovie] = useState(false);
  const [project, setProject] = useState<ProjectState>(EMPTY_PROJECT);
  const [localFilePath, setLocalFilePath] = useState("");
  const [outputFolder, setOutputFolder] = useState("");
  const [videoSrcUrl, setVideoSrcUrl] = useState("");

  const [partCount, setPartCount] = useState<number>(10);
  const [partInputText, setPartInputText] = useState<string>("10");
  const [activePartIdx, setActivePartIdx] = useState<number>(0);

  const [enableAiBurmese, setEnableAiBurmese] = useState<boolean>(true);
  const [geminiApiKey, setGeminiApiKey] = useState<string>("");
  const [voiceName, setVoiceName] = useState<"Kore" | "Puck">("Kore");
  const [resolution, setResolution] = useState<ExportResolution>("720p");
  const [recapMode, setRecapMode] = useState<RecapMode>("full_part");
  const [enablePartBadge, setEnablePartBadge] = useState<boolean>(true);
  const [savedCheckpoint, setSavedCheckpoint] = useState<ExportCheckpoint | null>(null);

  const [isLoadingMovie, setIsLoadingMovie] = useState(false);
  const [loadProgressPct, setLoadProgressPct] = useState(0);
  const [loadStatusText, setLoadStatusText] = useState("Loading video...");
  const [youtubeUrlInput, setYoutubeUrlInput] = useState("");
  const [youtubeError, setYoutubeError] = useState("");
  const [isExporting, setIsExporting] = useState(false);
  const [exportProgressPct, setExportProgressPct] = useState(0);
  const [statusMessage, setStatusMessage] = useState("");
  const [statusIsError, setStatusIsError] = useState(false);
  const [isDragging, setIsDragging] = useState(false);

  const [selectedIdx, setSelectedIdx] = useState(0);
  const [playheadMs, setPlayheadMs] = useState(0);
  const [isPlaying, setIsPlaying] = useState(false);
  const [showSubtitles, setShowSubtitles] = useState(true);

  const [hwStatus, setHwStatus] = useState<HardwareStatus>({
    encoder: "h264_videotoolbox",
    codec: "h264_videotoolbox",
    label: "Apple VideoToolbox (GPU)",
  });

  const fileInputRef = useRef<HTMLInputElement>(null);
  const videoRef = useRef<HTMLVideoElement>(null);
  const cancelRequestedRef = useRef<boolean>(false);

  function getParentDir(filePath: string): string {
    const idx = Math.max(filePath.lastIndexOf("/"), filePath.lastIndexOf("\\"));
    return idx > 0 ? filePath.slice(0, idx) : "";
  }

  useEffect(() => {
    document.documentElement.classList.toggle("dark", darkMode);
  }, [darkMode]);

  useEffect(() => {
    void detectHardwareEncoder()
      .then((s) => setHwStatus(s))
      .catch(() => undefined);
  }, []);

  // Load Gemini API key from OS Keychain (and auto-migrate & purge any legacy localStorage plaintext key)
  useEffect(() => {
    if (!isTauriRuntime()) return;
    void loadSecureApiKey()
      .then(async (keychainVal) => {
        if (keychainVal) {
          setGeminiApiKey(keychainVal);
          try {
            window.localStorage.removeItem("recapstudio_gemini_key");
          } catch {
            // ignore
          }
          return;
        }
        try {
          const legacy = window.localStorage.getItem("recapstudio_gemini_key")?.trim() ?? "";
          if (legacy) {
            setGeminiApiKey(legacy);
            await saveSecureApiKey(legacy);
            window.localStorage.removeItem("recapstudio_gemini_key");
          }
        } catch {
          // ignore
        }
      })
      .catch(() => undefined);
  }, []);

  // Live per-stage progress stream from Rust AI/FFmpeg pipeline
  useEffect(() => {
    if (!isTauriRuntime()) return;
    let active = true;
    let unlisten: (() => void) | undefined;
    void subscribeExportProgress((ev) => {
      if (!active) return;
      setStatusMessage(`Part ${ev.part_index}/${ev.part_count} • ${ev.stage}: ${ev.detail}`);
      const partBase = ((ev.part_index - 1) / Math.max(1, ev.part_count)) * 100;
      const partSpan = 100 / Math.max(1, ev.part_count);
      setExportProgressPct(Math.min(99, Math.round(partBase + (ev.percent / 100) * partSpan)));
    }).then((fn) => {
      if (active) {
        unlisten = fn;
      } else {
        fn();
      }
    });
    return () => {
      active = false;
      unlisten?.();
    };
  }, []);

  // Live YouTube download progress stream
  useEffect(() => {
    if (!isTauriRuntime()) return;
    let active = true;
    let unlisten: (() => void) | undefined;
    void subscribeYoutubeProgress((ev) => {
      if (!active) return;
      setLoadProgressPct(ev.percent);
      setLoadStatusText(`${ev.stage}: ${ev.detail}`);
    }).then((fn) => {
      if (active) {
        unlisten = fn;
      } else {
        fn();
      }
    });
    return () => {
      active = false;
      unlisten?.();
    };
  }, []);

  // Auto-detect resumable multi-part export checkpoint for current movie & output folder
  useEffect(() => {
    if (!hasMovie || !isTauriRuntime() || !localFilePath) {
      setSavedCheckpoint(null);
      return;
    }
    const targetDir = outputFolder || getParentDir(localFilePath);
    if (!targetDir) return;
    const ckPath = checkpointPathFor(targetDir, project.title);
    void loadExportCheckpoint(ckPath)
      .then((ck) => {
        if (ck && ck.part_count === partCount && ck.completed_part_indices.length > 0 && ck.completed_part_indices.length < partCount) {
          setSavedCheckpoint(ck);
        } else {
          setSavedCheckpoint(null);
        }
      })
      .catch(() => setSavedCheckpoint(null));
  }, [hasMovie, localFilePath, outputFolder, project.title, partCount]);

  const virtualParts = useMemo(
    () => buildVirtualParts(project.sourceDurationMs, partCount),
    [project.sourceDurationMs, partCount],
  );
  const activePart = virtualParts[activePartIdx] ?? virtualParts[0];

  const totalOutputMs = useMemo(
    () => project.segments.reduce((acc, s) => acc + s.ttsDurationMs, 0),
    [project.segments],
  );

  const activeSegment = project.segments[selectedIdx] ?? project.segments[0];

  useEffect(() => {
    const el = videoRef.current;
    if (!el || !videoSrcUrl) return;
    el.muted = project.muteOriginalAudio;
    if (isPlaying) {
      void el.play().catch(() => undefined);
    } else {
      el.pause();
    }
  }, [isPlaying, videoSrcUrl, project.muteOriginalAudio]);

  useEffect(() => {
    if (!isPlaying) return;
    const id = window.setInterval(() => {
      setPlayheadMs((prev) => {
        const next = prev + 100;
        if (next >= totalOutputMs) {
          setIsPlaying(false);
          return 0;
        }
        return next;
      });
    }, 100);
    return () => window.clearInterval(id);
  }, [isPlaying, totalOutputMs]);

  function applyPartCount(nextCount: number, durationMs = project.sourceDurationMs) {
    const clamped = Math.max(1, Math.min(50, Math.floor(nextCount)));
    setPartCount(clamped);
    setPartInputText(String(clamped));
    setActivePartIdx(0);
    setSelectedIdx(0);
    setPlayheadMs(0);

    const parts = buildVirtualParts(durationMs, clamped);
    const first = parts[0];
    if (first) {
      const segs = generateInBoundsSegments(first.startMs, first.endMs, durationMs, 1);
      setProject((prev) => ({ ...prev, segments: segs }));
    }
  }

  function handlePartInputChange(raw: string) {
    const digitsOnly = raw.replace(/[^0-9]/g, "");
    setPartInputText(digitsOnly);
    const parsed = Number.parseInt(digitsOnly, 10);
    if (Number.isFinite(parsed) && parsed >= 1 && parsed <= 50) {
      setPartCount(parsed);
      setActivePartIdx(0);
      const parts = buildVirtualParts(project.sourceDurationMs, parsed);
      const first = parts[0];
      if (first) {
        setProject((prev) => ({
          ...prev,
          segments: generateInBoundsSegments(first.startMs, first.endMs, prev.sourceDurationMs, 1),
        }));
      }
    }
  }

  function selectPart(partIdx: number) {
    const chosen = virtualParts[partIdx];
    if (!chosen) return;
    setActivePartIdx(partIdx);
    setSelectedIdx(0);
    setPlayheadMs(0);
    const segs = generateInBoundsSegments(
      chosen.startMs,
      chosen.endMs,
      project.sourceDurationMs,
      chosen.partIndex,
    );
    setProject((prev) => ({ ...prev, segments: segs }));
    if (videoRef.current && videoSrcUrl && segs[0]) {
      videoRef.current.currentTime = segs[0].sourceStartMs / 1000;
    }
  }

  function selectSegmentAndSeek(idx: number) {
    setSelectedIdx(idx);
    let offset = 0;
    for (let i = 0; i < idx; i++) {
      offset += project.segments[i]?.ttsDurationMs ?? 0;
    }
    setPlayheadMs(offset);
    const seg = project.segments[idx];
    if (videoRef.current && videoSrcUrl && seg) {
      videoRef.current.currentTime = seg.sourceStartMs / 1000;
    }
  }

  async function handlePickMovie() {
    if (isTauriRuntime()) {
      try {
        setIsLoadingMovie(true);
        setLoadProgressPct(25);
        setStatusMessage("");
        const picked = await pickLocalMovieFile();
        if (!picked) {
          setIsLoadingMovie(false);
          return;
        }
        setLoadProgressPct(65);
        const meta = await probeLocalMovie(picked);
        const durationMs = Math.max(2000, meta.duration_ms);
        const suggested = recommendPartCount(durationMs);
        const parts = buildVirtualParts(durationMs, suggested);
        const first = parts[0];

        setLocalFilePath(meta.path);
        setOutputFolder((prev) => prev || getParentDir(meta.path));
        setVideoSrcUrl(toPlayableVideoUrl(meta.path));
        setPartCount(suggested);
        setPartInputText(String(suggested));
        setActivePartIdx(0);
        setSelectedIdx(0);
        setPlayheadMs(0);
        setHasMovie(true);
        setProject((prev) => ({
          ...prev,
          title: meta.file_name.replace(/\.[^.]+$/, ""),
          sourceFileName: meta.file_name,
          sourceFileSizeGb: Number((meta.file_size_bytes / 1_073_741_824).toFixed(2)) || 0.01,
          sourceDurationMs: durationMs,
          sourceResolution: `${meta.width}x${meta.height}`,
          segments: first
            ? generateInBoundsSegments(first.startMs, first.endMs, durationMs, 1)
            : prev.segments,
        }));
        setLoadProgressPct(100);
      } catch (err) {
        setStatusMessage(err instanceof Error ? err.message : String(err));
      } finally {
        window.setTimeout(() => setIsLoadingMovie(false), 200);
      }
      return;
    }
    fileInputRef.current?.click();
  }

  function handleBrowserFile(file: File | undefined) {
    if (!file) return;
    setIsLoadingMovie(true);
    setLoadProgressPct(45);
    setStatusMessage("");

    const objectUrl = URL.createObjectURL(file);
    const probe = document.createElement("video");
    probe.preload = "metadata";

    const finish = (durationMs: number, w: number, h: number) => {
      const safeDur = Math.max(2000, durationMs);
      const suggested = recommendPartCount(safeDur);
      const parts = buildVirtualParts(safeDur, suggested);
      const first = parts[0];

      setLocalFilePath(file.name);
      setVideoSrcUrl((prev) => {
        if (prev.startsWith("blob:")) URL.revokeObjectURL(prev);
        return objectUrl;
      });
      setPartCount(suggested);
      setPartInputText(String(suggested));
      setActivePartIdx(0);
      setSelectedIdx(0);
      setPlayheadMs(0);
      setHasMovie(true);
      setProject((prev) => ({
        ...prev,
        title: file.name.replace(/\.[^.]+$/, ""),
        sourceFileName: file.name,
        sourceFileSizeGb: Number((file.size / 1_073_741_824).toFixed(2)) || 0.01,
        sourceDurationMs: safeDur,
        sourceResolution: w > 0 && h > 0 ? `${w}x${h}` : prev.sourceResolution,
        segments: first
          ? generateInBoundsSegments(first.startMs, first.endMs, safeDur, 1)
          : prev.segments,
      }));
      setLoadProgressPct(100);
      window.setTimeout(() => setIsLoadingMovie(false), 200);
    };

    probe.onloadedmetadata = () => {
      const ms = Number.isFinite(probe.duration) ? Math.round(probe.duration * 1000) : 0;
      finish(ms > 0 ? ms : 3_600_000, probe.videoWidth, probe.videoHeight);
    };
    probe.onerror = () => finish(3_600_000, 1920, 1080);
    probe.src = objectUrl;
  }

  async function handleLoadYoutubeUrl(rawOverride?: string) {
    const raw = (rawOverride ?? youtubeUrlInput).trim();
    if (!raw || isLoadingMovie) return;
    if (
      !raw.startsWith("https://youtube.com") &&
      !raw.startsWith("https://www.youtube.com") &&
      !raw.startsWith("https://m.youtube.com") &&
      !raw.startsWith("https://youtu.be")
    ) {
      setYoutubeError("Valid https://youtube.com သို့မဟုတ် https://youtu.be link ထည့်ပေးပါ။");
      return;
    }
    if (!isTauriRuntime()) {
      setYoutubeError("YouTube link download သည် Desktop App ထဲတွင်သာ အလုပ်လုပ်ပါသည်။");
      return;
    }
    setYoutubeError("");
    setStatusMessage("");
    setIsLoadingMovie(true);
    setLoadProgressPct(5);
    setLoadStatusText("Connecting to YouTube...");
    try {
      const res = await downloadYoutubeVideo({
        url: raw,
        outputDir: outputFolder || null,
        maxHeight: resolution === "720p" ? 720 : 1080,
      });
      const meta = res.metadata;
      const durationMs = Math.max(2000, meta.duration_ms);
      const suggested = recommendPartCount(durationMs);
      const parts = buildVirtualParts(durationMs, suggested);
      const first = parts[0];

      setLocalFilePath(meta.path);
      setOutputFolder((prev) => prev || getParentDir(meta.path));
      setVideoSrcUrl(toPlayableVideoUrl(meta.path));
      setPartCount(suggested);
      setPartInputText(String(suggested));
      setActivePartIdx(0);
      setSelectedIdx(0);
      setPlayheadMs(0);
      setHasMovie(true);
      setYoutubeUrlInput("");
      setProject((prev) => ({
        ...prev,
        title: `YouTube_${res.video_id}`,
        sourceFileName: meta.file_name,
        sourceFileSizeGb: Number((meta.file_size_bytes / 1_073_741_824).toFixed(2)) || 0.01,
        sourceDurationMs: durationMs,
        sourceResolution: `${meta.width}x${meta.height}`,
        segments: first
          ? generateInBoundsSegments(first.startMs, first.endMs, durationMs, 1)
          : prev.segments,
      }));
      setLoadProgressPct(100);
    } catch (err) {
      setYoutubeError(err instanceof Error ? err.message : String(err));
    } finally {
      window.setTimeout(() => setIsLoadingMovie(false), 200);
    }
  }

  async function handleChooseOutputFolder() {
    const picked = await pickOutputFolder();
    if (picked) {
      setOutputFolder(picked);
    }
  }

  async function handleCancelExport() {
    cancelRequestedRef.current = true;
    setStatusMessage("Stopping export...");
    await cancelLocalExport();
  }

  function handleApiKeyChange(next: string) {
    setGeminiApiKey(next);
    if (isTauriRuntime()) {
      void saveSecureApiKey(next).catch(() => undefined);
    }
  }

  async function handleResetCheckpoint() {
    const targetDir = outputFolder || getParentDir(localFilePath);
    if (targetDir && isTauriRuntime()) {
      await clearExportCheckpoint(checkpointPathFor(targetDir, project.title)).catch(() => undefined);
    }
    setSavedCheckpoint(null);
  }

  async function handleAutoCreateRecap(resumeFromCheckpoint = false) {
    if (isExporting || !hasMovie) return;
    if (enableAiBurmese && isTauriRuntime() && !geminiApiKey.trim()) {
      setStatusIsError(true);
      setStatusMessage("မြန်မာစကားပြော + စာတန်းထိုးအတွက် Gemini API Key ထည့်ပေးပါ။");
      return;
    }
    cancelRequestedRef.current = false;
    setStatusIsError(false);
    setIsExporting(true);
    setExportProgressPct(5);
    setStatusMessage(
      enableAiBurmese
        ? `AI Burmese Script + Voice + Subtitles (${partCount} parts)...`
        : `Preparing ${partCount} part(s) via ${hwStatus.label}...`,
    );

    try {
      if (isTauriRuntime() && localFilePath) {
        const targetDir = outputFolder || getParentDir(localFilePath);
        const safeBaseName = sanitizeMovieSlug(project.title);
        const ckPath = targetDir ? checkpointPathFor(targetDir, project.title) : "";
        const allParts = customMode ? (activePart ? [activePart] : []) : virtualParts;

        const completedIndices: number[] =
          resumeFromCheckpoint && savedCheckpoint && !customMode
            ? [...savedCheckpoint.completed_part_indices]
            : [];
        const partsToExport =
          resumeFromCheckpoint && savedCheckpoint && !customMode
            ? remainingPartsFromCheckpoint(allParts, completedIndices)
            : allParts;

        let rollingStorySummary =
          resumeFromCheckpoint && savedCheckpoint ? savedCheckpoint.rolling_story_summary : "";
        const scriptSections: string[] =
          resumeFromCheckpoint && savedCheckpoint && savedCheckpoint.script_sections.length > 0
            ? [...savedCheckpoint.script_sections]
            : [
                `# ${project.title} — Burmese Movie Recap Master Script\n\n- Parts: ${allParts.length}\n- Format: ${project.aspectRatio} (${resolution})\n\n`,
              ];
        let verifiedCount = completedIndices.length;

        for (let i = 0; i < partsToExport.length; i++) {
          if (cancelRequestedRef.current) {
            setStatusMessage(`Export ကို Part ${completedIndices.length} အပြီးမှာ ရပ်တန့်လိုက်ပါပြီ။ (Checkpoint သိမ်းပြီး)`);
            return;
          }
          const part = partsToExport[i];
          if (!part) continue;

          const paddedIdx = String(part.partIndex).padStart(2, "0");
          const outPath = targetDir
            ? `${targetDir}/${safeBaseName}_part_${paddedIdx}.mp4`
            : `${localFilePath}.part_${paddedIdx}.recap.mp4`;

          if (enableAiBurmese && !customMode) {
            setStatusMessage(
              `Part ${part.partIndex} / ${allParts.length} — AI မြန်မာစကားပြော + စာတန်းထိုး + Keyframes ထုတ်နေပါသည်...`,
            );
            const res = await runAiBurmeseRecapPart({
              gemini_api_key: geminiApiKey.trim(),
              input_path: localFilePath,
              output_path: outPath,
              movie_title: project.title,
              total_source_duration_ms: project.sourceDurationMs,
              part_index: part.partIndex,
              part_count: partCount,
              part_start_ms: part.startMs,
              part_end_ms: part.endMs,
              aspect_ratio: project.aspectRatio,
              resolution,
              recap_mode: recapMode,
              voice_name: voiceName,
              copyright_config: {
                max_clip_ms: project.maxClipMs,
                alternate_horizontal_flip: project.alternateHorizontalFlip,
                zoom_factor: project.zoomFactor,
                brightness_shift: 0.02,
                source_audio_gain_db: project.muteOriginalAudio ? -100.0 : -24.0,
              },
              previous_story_summary: rollingStorySummary || null,
              enable_part_badge: enablePartBadge,
              enable_keyframe_grounding: true,
            });
            if (res.story_summary) {
              rollingStorySummary = res.story_summary;
            }
            if (res.part_script_markdown) {
              scriptSections.push(res.part_script_markdown);
            }
            if (res.verified) {
              verifiedCount += 1;
            }
          } else if (!customMode) {
            setStatusMessage(
              `Exporting Part ${part.partIndex} / ${allParts.length} (${formatHumanDuration(part.durationMs)})...`,
            );
            const res = await runFullPartExport({
              inputPath: localFilePath,
              outputPath: outPath,
              partStartMs: part.startMs,
              partEndMs: part.endMs,
              aspectRatio: project.aspectRatio,
              resolution,
              horizontalFlip: project.alternateHorizontalFlip && part.partIndex % 2 === 0,
            });
            if (res.verified) {
              verifiedCount += 1;
            }
          } else {
            setStatusMessage(`Exporting Custom Part ${part.partIndex}...`);
            await runLocalVirtualExport({
              inputPath: localFilePath,
              outputPath: outPath,
              aspectRatio: project.aspectRatio,
              requestJson: buildRecapCoreRequestJson(project),
            });
            verifiedCount += 1;
          }

          if (!customMode && ckPath) {
            completedIndices.push(part.partIndex);
            const nextCk: ExportCheckpoint = {
              movie_title: project.title,
              part_count: partCount,
              aspect_ratio: project.aspectRatio,
              resolution,
              completed_part_indices: [...completedIndices],
              rolling_story_summary: rollingStorySummary,
              script_sections: [...scriptSections],
              updated_at_unix: Math.floor(Date.now() / 1000),
            };
            await saveExportCheckpoint(ckPath, nextCk).catch(() => undefined);
            setSavedCheckpoint(nextCk);
          }

          setExportProgressPct(Math.round((completedIndices.length / Math.max(1, allParts.length)) * 100));
        }

        if (enableAiBurmese && !customMode && targetDir && scriptSections.length > 1) {
          await writeMasterRecapScript(
            `${targetDir}/${safeBaseName}_recap_script_full.md`,
            scriptSections.join(""),
          );
        }

        if (ckPath && !customMode) {
          await clearExportCheckpoint(ckPath).catch(() => undefined);
          setSavedCheckpoint(null);
        }

        setStatusMessage(
          enableAiBurmese
            ? `ပြီးပါပြီ! Verified ${verifiedCount}/${allParts.length} ပိုင်း (MP4 + SRT + Script) သိမ်းပြီးပါပြီ။`
            : `ပြီးပါပြီ! Verified ${verifiedCount}/${allParts.length} ပိုင်းလုံး သိမ်းပြီးပါပြီ။`,
        );
      } else {
        setExportProgressPct(100);
        setStatusMessage(
          `ပြီးပါပြီ! ${partCount} ပိုင်း (${project.aspectRatio}) အတွက် Virtual Plan အသင့်ဖြစ်ပါပြီ။`,
        );
      }
    } catch (err) {
      if (cancelRequestedRef.current) {
        setStatusIsError(false);
        setStatusMessage("Export ကို ရပ်တန့်လိုက်ပါပြီ။");
      } else {
        setStatusIsError(true);
        const exact =
          err instanceof Error
            ? err.message
            : typeof err === "string"
              ? err
              : JSON.stringify(err);
        setStatusMessage(exact || "Export failed");
      }
    } finally {
      setIsExporting(false);
    }
  }

  function handleApproveAssistantAction(action: PendingRecapAction) {
    if (action.part_count) {
      applyPartCount(action.part_count);
    }
    if (action.aspect_ratio) {
      setProject((p) => ({ ...p, aspectRatio: action.aspect_ratio as AspectRatio }));
    }
    if (action.resolution) {
      setResolution(action.resolution);
    }
    if (action.voice_name) {
      setVoiceName(action.voice_name);
    }
    if (action.recap_mode) {
      setRecapMode(action.recap_mode);
    }
    if (typeof action.enable_part_badge === "boolean") {
      setEnablePartBadge(action.enable_part_badge);
    }
    if (action.youtube_url) {
      setYoutubeUrlInput(action.youtube_url);
      void handleLoadYoutubeUrl(action.youtube_url);
      return;
    }
    setStatusIsError(false);
    setStatusMessage(`Assistant Settings ပြောင်းပြီးပါပြီ — ${action.summary}`);
  }

  function addSegment() {
    setProject((prev) => {
      const last = prev.segments[prev.segments.length - 1];
      const nextStart = Math.min(
        Math.max(0, prev.sourceDurationMs - 4000),
        (last?.sourceEndMs ?? 0) + 2000,
      );
      const nextEnd = Math.min(prev.sourceDurationMs, nextStart + 6000);
      const dur = Math.max(1500, nextEnd - nextStart);
      const nextSeq = prev.segments.length + 1;
      return {
        ...prev,
        segments: [
          ...prev.segments,
          {
            sequenceIndex: nextSeq,
            sourceStartMs: nextStart,
            sourceEndMs: Math.min(prev.sourceDurationMs, nextStart + dur),
            ttsDurationMs: dur,
            narrationText: `အပိုင်း #${nextSeq} စာသားထည့်ပါ။`,
            emotionTone: "dramatic",
          },
        ],
      };
    });
  }

  function removeSegment(index: number) {
    setProject((prev) => {
      if (prev.segments.length <= 1) return prev;
      return {
        ...prev,
        segments: prev.segments
          .filter((_, i) => i !== index)
          .map((s, i) => ({ ...s, sequenceIndex: i + 1 })),
      };
    });
    setSelectedIdx((prev) => Math.max(0, Math.min(prev, project.segments.length - 2)));
  }

  const perPartDurationMs = Math.max(1000, Math.floor(project.sourceDurationMs / Math.max(1, partCount)));

  return (
    <div className="flex h-screen flex-col overflow-hidden bg-[var(--l0-canvas)] text-[var(--text-primary)]">
      <input
        ref={fileInputRef}
        type="file"
        accept="video/*,.mkv,.mp4,.mov"
        className="hidden"
        onChange={(e) => handleBrowserFile(e.target.files?.[0])}
      />

      {/* Minimal Calm Top Bar */}
      <header className="flex h-12 shrink-0 items-center justify-between border-b border-[var(--hairline)] bg-[var(--l1-panel)] px-5">
        <div className="flex items-center gap-2.5">
          {customMode ? (
            <button
              type="button"
              onClick={() => setCustomMode(false)}
              className="flex h-8 items-center gap-1.5 rounded-lg px-2.5 text-[13px] font-medium text-[var(--text-secondary)] hover:bg-[var(--l2-surface)] hover:text-[var(--text-primary)] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)]"
            >
              <ArrowLeft className="h-4 w-4" />
              <span>Simple Mode</span>
            </button>
          ) : (
            <>
              <div className="flex h-7 w-7 items-center justify-center rounded-lg bg-[var(--accent)] text-white">
                <Film className="h-3.5 w-3.5" />
              </div>
              <span className="text-[14px] font-semibold tracking-tight">RecapStudio</span>
            </>
          )}
        </div>

        <div className="flex items-center gap-2">
          <button
            type="button"
            onClick={() => setAssistantOpen(true)}
            className="flex h-8 items-center gap-1.5 rounded-lg border border-[var(--control-border)] bg-[var(--l2-surface)] px-3 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:bg-[var(--l3-active)] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)]"
          >
            <MessageSquare className="h-3.5 w-3.5 text-[var(--accent)]" />
            <span>AI Assistant</span>
          </button>

          {hasMovie && !customMode && (
            <button
              type="button"
              onClick={() => setCustomMode(true)}
              className="flex h-8 items-center gap-1.5 rounded-lg border border-[var(--control-border)] bg-[var(--l2-surface)] px-3 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:bg-[var(--l3-active)] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)]"
            >
              <SlidersHorizontal className="h-3.5 w-3.5" />
              <span>Custom ဖြတ်ရန်</span>
            </button>
          )}

          {customMode && (
            <button
              type="button"
              disabled={isExporting}
              onClick={() => void handleAutoCreateRecap()}
              className="flex h-8 items-center gap-1.5 rounded-lg bg-[var(--accent)] px-3.5 text-[12px] font-semibold text-white hover:bg-[var(--accent-hover)] disabled:opacity-50"
            >
              <Download className="h-3.5 w-3.5" />
              <span>{isExporting ? "Exporting..." : `Export Part ${activePart?.partIndex ?? 1}`}</span>
            </button>
          )}

          <button
            type="button"
            aria-label="Toggle color theme"
            onClick={() => setDarkMode((d) => !d)}
            className="flex h-8 w-8 items-center justify-center rounded-lg text-[var(--text-secondary)] hover:bg-[var(--l2-surface)] hover:text-[var(--text-primary)] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)]"
          >
            {darkMode ? <Sun className="h-4 w-4" /> : <Moon className="h-4 w-4" />}
          </button>
        </div>
      </header>

      {/* =================================================================== */}
      {/* SIMPLE AUTO MODE (Default — Zero-Knowledge, Calm, 1-Click AI Flow)  */}
      {/* =================================================================== */}
      {!customMode ? (
        <main
          onDragOver={(e) => {
            e.preventDefault();
            setIsDragging(true);
          }}
          onDragLeave={() => setIsDragging(false)}
          onDrop={(e) => {
            e.preventDefault();
            setIsDragging(false);
            handleBrowserFile(e.dataTransfer.files[0]);
          }}
          className="flex flex-1 flex-col items-center justify-start overflow-y-auto px-6 py-4"
        >
          {!hasMovie ? (
            /* Step 1: Ultra-Clean Drop Zone */
            <div className="w-full max-w-lg text-center">
              <button
                type="button"
                onClick={() => void handlePickMovie()}
                className={`group flex w-full flex-col items-center justify-center gap-4 rounded-2xl border border-dashed px-8 py-16 transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)] ${
                  isDragging
                    ? "border-[var(--accent)] bg-[var(--accent-soft)]"
                    : "border-[var(--control-border)] bg-[var(--l1-panel)] hover:border-[var(--text-secondary)] hover:bg-[var(--l2-surface)]"
                }`}
              >
                <div className="flex h-14 w-14 items-center justify-center rounded-2xl bg-[var(--l2-surface)] text-[var(--accent)]">
                  <FolderOpen className="h-6 w-6" />
                </div>
                <div className="space-y-1.5">
                  <h1 className="myanmar-prose text-[18px] font-semibold text-[var(--text-primary)]">
                    ဇာတ်ကားဗီဒီယို ထည့်ပါ
                  </h1>
                  <p className="text-[13px] text-[var(--text-secondary)]">
                    4K / HD ဖိုင်ကို ဒီထဲဆွဲထည့်ပါ (သို့) နှိပ်ပြီး ရွေးပါ
                  </p>
                </div>
                <span className="mt-2 inline-flex h-10 items-center rounded-lg bg-[var(--accent)] px-5 text-[13px] font-semibold text-white">
                  Choose Video
                </span>
              </button>

              {/* YouTube URL Ingest Bar */}
              <form
                onSubmit={(e) => {
                  e.preventDefault();
                  void handleLoadYoutubeUrl();
                }}
                className="mt-4 rounded-2xl border border-[var(--hairline)] bg-[var(--l1-panel)] p-3.5 text-left"
              >
                <label
                  htmlFor="youtube-url-input"
                  className="mb-2 flex items-center gap-1.5 text-[12px] font-medium text-[var(--text-secondary)]"
                >
                  <Link2 className="h-3.5 w-3.5 text-[var(--accent)]" />
                  <span>သို့မဟုတ် YouTube Link ထည့်ပါ</span>
                </label>
                <div className="flex items-center gap-2">
                  <input
                    id="youtube-url-input"
                    type="url"
                    value={youtubeUrlInput}
                    disabled={isLoadingMovie}
                    onChange={(e) => {
                      setYoutubeUrlInput(e.target.value);
                      if (youtubeError) setYoutubeError("");
                    }}
                    placeholder="https://www.youtube.com/watch?v=..."
                    className="font-mono-tc h-9 flex-1 rounded-lg border border-[var(--control-border)] bg-[var(--l0-canvas)] px-3 text-[12px] text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none disabled:opacity-60"
                  />
                  <button
                    type="submit"
                    disabled={isLoadingMovie || !youtubeUrlInput.trim()}
                    className="h-9 shrink-0 rounded-lg bg-[var(--accent)] px-4 text-[12px] font-semibold text-white hover:bg-[var(--accent-hover)] disabled:opacity-50"
                  >
                    {isLoadingMovie ? "Loading..." : "Load"}
                  </button>
                </div>
                {youtubeError && (
                  <p role="alert" className="mt-2 text-[12px] text-[var(--danger)]">
                    {youtubeError}
                  </p>
                )}
              </form>

              {isLoadingMovie && (
                <div className="mt-3 rounded-xl bg-[var(--l1-panel)] p-3 text-left">
                  <div className="mb-1.5 flex items-center justify-between gap-2 text-[12px]">
                    <span className="truncate">{loadStatusText}</span>
                    <div className="flex shrink-0 items-center gap-2">
                      <span className="font-mono-tc">{loadProgressPct}%</span>
                      <button
                        type="button"
                        onClick={() => void cancelLocalExport()}
                        className="rounded border border-[var(--control-border)] px-2 py-0.5 text-[11px] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                      >
                        Stop
                      </button>
                    </div>
                  </div>
                  <div className="h-1.5 overflow-hidden rounded-sm bg-[var(--l3-active)]">
                    <div
                      style={{ width: `${loadProgressPct}%` }}
                      className="h-full bg-[var(--accent)] transition-all"
                    />
                  </div>
                </div>
              )}
            </div>
          ) : (
            /* Step 2: Movie Loaded — ONE Simple Question: How many parts? */
            <div className="w-full max-w-xl space-y-3.5">
              {/* Loaded Movie Summary Card */}
              <div className="flex items-center justify-between gap-4 rounded-2xl border border-[var(--hairline)] bg-[var(--l1-panel)] px-4 py-3">
                <div className="flex min-w-0 items-center gap-3.5">
                  <div className="flex h-12 w-12 shrink-0 items-center justify-center rounded-xl bg-[var(--l2-surface)] text-[var(--accent)]">
                    <Film className="h-5 w-5" />
                  </div>
                  <div className="min-w-0">
                    <h2 className="truncate text-[15px] font-semibold">{project.title}</h2>
                    <p className="mt-0.5 font-mono-tc text-[12px] text-[var(--text-secondary)]">
                      {formatHumanDuration(project.sourceDurationMs)} • {project.sourceFileSizeGb}{" "}
                      GB • {project.sourceResolution}
                    </p>
                  </div>
                </div>
                <button
                  type="button"
                  onClick={() => void handlePickMovie()}
                  className="h-8 shrink-0 rounded-lg border border-[var(--control-border)] bg-[var(--l2-surface)] px-3 text-[12px] font-medium text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                >
                  ပြောင်းမယ်
                </button>
              </div>

              {/* Single Focused Automation Card */}
              <div className="space-y-4 rounded-2xl border border-[var(--hairline)] bg-[var(--l1-panel)] p-5">
                <div className="space-y-3">
                  <label
                    htmlFor="part-count-input"
                    className="myanmar-prose block text-[15px] font-semibold"
                  >
                    ဒီဇာတ်ကားကို ဘယ်နှပိုင်း ထုတ်ချင်လဲ?
                  </label>

                  <div className="flex items-center gap-3">
                    <input
                      id="part-count-input"
                      type="text"
                      inputMode="numeric"
                      value={partInputText}
                      onChange={(e) => handlePartInputChange(e.target.value)}
                      placeholder="10"
                      className="font-mono-tc h-12 w-28 rounded-xl border border-[var(--control-border)] bg-[var(--l0-canvas)] px-4 text-center text-[20px] font-semibold text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none"
                    />
                    <div className="flex flex-wrap gap-1.5">
                      {QUICK_PARTS.map((n) => (
                        <button
                          key={n}
                          type="button"
                          aria-pressed={partCount === n}
                          onClick={() => applyPartCount(n)}
                          className={`h-9 rounded-lg px-3 font-mono-tc text-[13px] font-medium transition-colors ${
                            partCount === n
                              ? "bg-[var(--l3-active)] text-[var(--text-primary)] ring-1 ring-[var(--accent)]"
                              : "bg-[var(--l2-surface)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                          }`}
                        >
                          {n} ပိုင်း
                        </button>
                      ))}
                    </div>
                  </div>

                  <p className="myanmar-prose text-[13px] text-[var(--text-secondary)]">
                    တစ်ပိုင်းလျှင် ဇာတ်ကား{" "}
                    <strong className="font-mono-tc text-[var(--text-primary)]">
                      {formatHumanDuration(perPartDurationMs)}
                    </strong>{" "}
                    စာကို Copyright-safe & Auto Recap အဖြစ် နောက်ကွယ်ကနေ အလိုအလျောက်
                    ထုတ်ပေးပါမယ်။
                  </p>
                </div>

                {/* Compact Format & Quality Row (720p Default / 1080p) */}
                <div className="flex flex-wrap items-center justify-between gap-3 border-t border-[var(--hairline)] pt-4">
                  <div className="flex items-center gap-2">
                    <span className="text-[12px] text-[var(--text-secondary)]">Format</span>
                    <div className="flex rounded-lg bg-[var(--l0-canvas)] p-0.5">
                      {(["9:16", "16:9"] as const).map((ratio: AspectRatio) => (
                        <button
                          key={ratio}
                          type="button"
                          aria-pressed={project.aspectRatio === ratio}
                          onClick={() => setProject((p) => ({ ...p, aspectRatio: ratio }))}
                          className={`h-8 rounded-md px-3 text-[12px] font-medium transition-colors ${
                            project.aspectRatio === ratio
                              ? "bg-[var(--l2-surface)] text-[var(--text-primary)]"
                              : "text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                          }`}
                        >
                          {ratio === "9:16" ? "9:16 Reels" : "16:9 YouTube"}
                        </button>
                      ))}
                    </div>
                  </div>

                  <div className="flex items-center gap-2">
                    <span className="text-[12px] text-[var(--text-secondary)]">Quality</span>
                    <div className="flex rounded-lg bg-[var(--l0-canvas)] p-0.5">
                      {(["720p", "1080p"] as const).map((res) => (
                        <button
                          key={res}
                          type="button"
                          aria-pressed={resolution === res}
                          onClick={() => setResolution(res)}
                          className={`h-8 rounded-md px-3 font-mono-tc text-[12px] font-medium transition-colors ${
                            resolution === res
                              ? "bg-[var(--l2-surface)] text-[var(--text-primary)]"
                              : "text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                          }`}
                        >
                          {res}
                        </button>
                      ))}
                    </div>
                  </div>
                </div>

                {/* AI Burmese Voice-Over + Subtitles Toggle */}
                <div className="space-y-3 border-t border-[var(--hairline)] pt-4">
                  <StudioSwitch
                    id="ai-burmese-switch"
                    label="မြန်မာစကားပြော + စာတန်းထိုး (AI)"
                    description="Gemini ဖြင့် ဇာတ်လမ်းအကျဉ်း + မြန်မာအသံ + စာတန်းထိုး တစ်ခါတည်းထည့်မည်"
                    checked={enableAiBurmese}
                    onChange={setEnableAiBurmese}
                  />

                  {enableAiBurmese && (
                    <div className="flex flex-col gap-2.5 rounded-xl bg-[var(--l0-canvas)] p-3 sm:flex-row sm:items-center">
                      <input
                        type="password"
                        value={geminiApiKey}
                        onChange={(e) => handleApiKeyChange(e.target.value)}
                        placeholder="Gemini API Key (AIza...)"
                        aria-label="Gemini API Key"
                        className="font-mono-tc h-9 flex-1 rounded-lg border border-[var(--control-border)] bg-[var(--l1-panel)] px-3 text-[12px] text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none"
                      />
                      <div className="flex shrink-0 rounded-lg bg-[var(--l1-panel)] p-0.5 border border-[var(--hairline)]">
                        {(["Kore", "Puck"] as const).map((v) => (
                          <button
                            key={v}
                            type="button"
                            aria-pressed={voiceName === v}
                            onClick={() => setVoiceName(v)}
                            className={`h-8 rounded-md px-2.5 text-[11px] font-medium transition-colors ${
                              voiceName === v
                                ? "bg-[var(--l3-active)] text-[var(--text-primary)]"
                                : "text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                            }`}
                          >
                            {v === "Kore" ? "မိန်းကလေးအသံ" : "ယောက်ျားလေးအသံ"}
                          </button>
                        ))}
                      </div>
                    </div>
                  )}

                  {enableAiBurmese && (
                    <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl bg-[var(--l0-canvas)] px-3 py-2">
                      <span className="text-[12px] text-[var(--text-secondary)]">Recap Style</span>
                      <div className="flex rounded-lg border border-[var(--hairline)] bg-[var(--l1-panel)] p-0.5">
                        {(["full_part", "condensed_highlights"] as const).map((m) => (
                          <button
                            key={m}
                            type="button"
                            aria-pressed={recapMode === m}
                            onClick={() => setRecapMode(m)}
                            className={`h-7 rounded-md px-2.5 text-[11px] font-medium transition-colors ${
                              recapMode === m
                                ? "bg-[var(--l3-active)] text-[var(--text-primary)]"
                                : "text-[var(--text-muted)] hover:text-[var(--text-primary)]"
                            }`}
                          >
                            {m === "full_part" ? "Full Part" : "Viral Highlights"}
                          </button>
                        ))}
                      </div>
                    </div>
                  )}

                  {enableAiBurmese && (
                    <StudioSwitch
                      id="part-badge-switch"
                      label="Part Badge (အပိုင်း ၁ / ၁၀)"
                      description="ဗီဒီယိုထောင့်တွင် အပိုင်းနံပါတ်တံဆိပ်နှင့် -14 LUFS အသံညှိမှု ထည့်မည်"
                      checked={enablePartBadge}
                      onChange={setEnablePartBadge}
                    />
                  )}
                </div>

                {/* Custom Save Location Row */}
                <div className="flex items-center justify-between gap-3 border-t border-[var(--hairline)] pt-4">
                  <div className="min-w-0">
                    <span className="block text-[12px] text-[var(--text-secondary)]">Save To</span>
                    <p
                      title={outputFolder || "Same folder as source video"}
                      className="truncate font-mono-tc text-[12px] text-[var(--text-primary)]"
                    >
                      {outputFolder || "Same folder as source video"}
                    </p>
                  </div>
                  <div className="flex shrink-0 items-center gap-1.5">
                    <button
                      type="button"
                      disabled={isExporting}
                      onClick={() => void handleChooseOutputFolder()}
                      className="flex h-8 items-center gap-1.5 rounded-lg border border-[var(--control-border)] bg-[var(--l2-surface)] px-2.5 text-[12px] font-medium text-[var(--text-primary)] hover:bg-[var(--l3-active)] disabled:opacity-50"
                    >
                      <FolderOpen className="h-3.5 w-3.5" />
                      <span>Choose</span>
                    </button>
                    {outputFolder && (
                      <button
                        type="button"
                        title="Open folder in Finder"
                        onClick={() => void openOutputFolder(outputFolder)}
                        className="flex h-8 items-center gap-1 rounded-lg border border-[var(--control-border)] bg-[var(--l2-surface)] px-2.5 text-[12px] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                      >
                        <ExternalLink className="h-3.5 w-3.5" />
                        <span>Open</span>
                      </button>
                    )}
                  </div>
                </div>

                {/* Resumable Checkpoint Banner */}
                {savedCheckpoint && !isExporting && (
                  <div className="flex items-center justify-between gap-3 rounded-xl border border-[var(--control-border)] bg-[var(--l0-canvas)] px-3.5 py-2.5">
                    <div className="min-w-0">
                      <p className="myanmar-prose text-[12px] font-medium text-[var(--text-primary)]">
                        အပိုင်း {savedCheckpoint.completed_part_indices.length} / {savedCheckpoint.part_count} ပြီးထားသော Checkpoint တွေ့ရှိပါသည်။
                      </p>
                      <p className="font-mono-tc text-[11px] text-[var(--text-muted)]">
                        Resume from Part {savedCheckpoint.completed_part_indices.length + 1} (story memory preserved)
                      </p>
                    </div>
                    <div className="flex shrink-0 items-center gap-1.5">
                      <button
                        type="button"
                        onClick={() => void handleAutoCreateRecap(true)}
                        className="h-8 rounded-lg bg-[var(--accent)] px-3 text-[12px] font-medium text-white hover:bg-[var(--accent-hover)]"
                      >
                        Resume
                      </button>
                      <button
                        type="button"
                        onClick={() => void handleResetCheckpoint()}
                        className="h-8 rounded-lg border border-[var(--control-border)] px-2.5 text-[12px] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                      >
                        Reset
                      </button>
                    </div>
                  </div>
                )}

                {/* Progress Bar + Cancel Button when Exporting */}
                {isExporting && (
                  <div className="space-y-2">
                    <div className="flex justify-between font-mono-tc text-[12px] text-[var(--text-secondary)]">
                      <span>{statusMessage}</span>
                      <span>{exportProgressPct}%</span>
                    </div>
                    <div className="h-2 overflow-hidden rounded-sm bg-[var(--l3-active)]">
                      <div
                        style={{ width: `${exportProgressPct}%` }}
                        className="h-full bg-[var(--accent)] transition-all"
                      />
                    </div>
                  </div>
                )}

                {!isExporting && statusMessage && (
                  <div
                    className={`flex items-start justify-between gap-2 rounded-xl border px-3.5 py-2.5 text-[12px] ${
                      statusIsError
                        ? "border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--text-primary)]"
                        : "border-[var(--hairline)] bg-[var(--l2-surface)] text-[var(--text-primary)]"
                    }`}
                  >
                    <div className="flex items-start gap-2 min-w-0">
                      {statusIsError ? (
                        <AlertCircle className="mt-0.5 h-4 w-4 shrink-0 text-[var(--accent)]" />
                      ) : (
                        <Check className="mt-0.5 h-4 w-4 shrink-0 text-emerald-500" />
                      )}
                      <span className="myanmar-prose break-words select-text">{statusMessage}</span>
                    </div>
                    {!statusIsError && outputFolder && (
                      <button
                        type="button"
                        onClick={() => void openOutputFolder(outputFolder)}
                        className="shrink-0 rounded-md bg-[var(--l3-active)] px-2.5 py-1 text-[11px] font-medium text-[var(--text-primary)] hover:bg-[var(--l1-panel)]"
                      >
                        Folder ဖွင့်ကြည့်ရန်
                      </button>
                    )}
                  </div>
                )}

                {/* Primary Action (or Stop Button while Exporting) */}
                {isExporting ? (
                  <button
                    type="button"
                    onClick={() => void handleCancelExport()}
                    className="flex h-12 w-full items-center justify-center gap-2 rounded-xl border border-[var(--accent)] bg-[var(--accent-soft)] text-[14px] font-semibold text-[var(--text-primary)] transition-colors hover:bg-[var(--accent)] hover:text-white focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)]"
                  >
                    <Square className="h-4 w-4 fill-current" />
                    <span>ရပ်မယ် (Stop Export • {exportProgressPct}%)</span>
                  </button>
                ) : (
                  <button
                    type="button"
                    onClick={() => void handleAutoCreateRecap()}
                    className="flex h-12 w-full items-center justify-center gap-2 rounded-xl bg-[var(--accent)] text-[14px] font-semibold text-white transition-colors hover:bg-[var(--accent-hover)] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)] focus-visible:ring-offset-2 focus-visible:ring-offset-[var(--l1-panel)]"
                  >
                    <Download className="h-4 w-4" />
                    <span>
                      Auto Create {partCount} {partCount === 1 ? "Part" : "Parts"}
                    </span>
                  </button>
                )}
              </div>
            </div>
          )}
        </main>
      ) : (
        /* =================================================================== */
        /* CUSTOM EDITOR MODE (Opened ONLY when user clicks "Custom ဖြတ်ရန်")   */
        /* =================================================================== */
        <>
          <div className="grid min-h-0 flex-1 grid-cols-[260px_1fr_320px]">
            {/* Left: Part Selector + Copyright Switches */}
            <aside className="flex min-h-0 flex-col gap-4 overflow-y-auto border-r border-[var(--hairline)] bg-[var(--l1-panel)] p-4">
              <div>
                <div className="mb-2 flex items-center justify-between text-[12px] font-semibold">
                  <span>Parts ({partCount})</span>
                  <span className="font-mono-tc text-[11px] text-[var(--text-muted)]">
                    Part {activePart?.partIndex ?? 1}
                  </span>
                </div>
                <div className="max-h-48 space-y-1 overflow-y-auto pr-1">
                  {virtualParts.map((part, idx) => (
                    <button
                      key={part.partIndex}
                      type="button"
                      onClick={() => selectPart(idx)}
                      className={`flex w-full items-center justify-between rounded-lg px-2.5 py-1.5 font-mono-tc text-[11px] transition-colors ${
                        idx === activePartIdx
                          ? "bg-[var(--l3-active)] font-semibold text-[var(--text-primary)]"
                          : "text-[var(--text-muted)] hover:bg-[var(--l2-surface)] hover:text-[var(--text-primary)]"
                      }`}
                    >
                      <span>Part {part.partIndex}</span>
                      <span>{formatHumanDuration(part.durationMs)}</span>
                    </button>
                  ))}
                </div>
              </div>

              <div className="space-y-3 border-t border-[var(--hairline)] pt-4">
                <div>
                  <div className="mb-1.5 flex justify-between text-[12px]">
                    <span className="text-[var(--text-secondary)]">Max Cut</span>
                    <span className="font-mono-tc">{(project.maxClipMs / 1000).toFixed(1)}s</span>
                  </div>
                  <input
                    type="range"
                    min={1500}
                    max={6000}
                    step={500}
                    value={project.maxClipMs}
                    onChange={(e) =>
                      setProject((p) => ({ ...p, maxClipMs: Number(e.target.value) }))
                    }
                    className="studio-range"
                  />
                </div>

                <StudioSwitch
                  id="custom-hflip"
                  label="Alternate H-Flip"
                  checked={project.alternateHorizontalFlip}
                  onChange={(v) => setProject((p) => ({ ...p, alternateHorizontalFlip: v }))}
                />
                <StudioSwitch
                  id="custom-mute"
                  label="Mute Source Audio"
                  checked={project.muteOriginalAudio}
                  onChange={(v) => setProject((p) => ({ ...p, muteOriginalAudio: v }))}
                />
              </div>
            </aside>

            {/* Center: Live Cinema Stage */}
            <main className="cinema-stage relative flex min-h-0 flex-col items-center justify-center p-5">
              <div
                className={`relative flex flex-col justify-end overflow-hidden rounded-xl border border-white/10 bg-[#0d1118] shadow-2xl ${
                  project.aspectRatio === "16:9"
                    ? "aspect-video w-full max-w-[680px]"
                    : "aspect-[9/16] h-full max-h-[410px]"
                }`}
              >
                {videoSrcUrl && (
                  <video
                    ref={videoRef}
                    src={videoSrcUrl}
                    preload="metadata"
                    playsInline
                    style={{
                      transform: `scale(${project.zoomFactor}) scaleX(${
                        project.alternateHorizontalFlip && selectedIdx % 2 === 1 ? -1 : 1
                      })`,
                    }}
                    className="absolute inset-0 h-full w-full object-cover"
                  />
                )}
                {showSubtitles && (
                  <div className="relative z-10 mx-4 mb-4 rounded-lg bg-black/80 px-3.5 py-2 text-center">
                    <p className="myanmar-prose text-[13px] font-medium text-white">
                      {activeSegment?.narrationText ?? ""}
                    </p>
                  </div>
                )}
              </div>

              <div className="liquid-glass mt-4 flex items-center gap-3 rounded-xl px-3.5 py-2 text-white">
                <button
                  type="button"
                  aria-label={isPlaying ? "Pause" : "Play"}
                  onClick={() => setIsPlaying((p) => !p)}
                  className="flex h-8 w-8 items-center justify-center rounded-lg bg-[var(--accent)] text-white"
                >
                  {isPlaying ? <Pause className="h-4 w-4" /> : <Play className="h-4 w-4" />}
                </button>
                <span className="font-mono-tc text-[12px]">
                  {formatTimecode(playheadMs)} / {formatTimecode(totalOutputMs)}
                </span>
                <button
                  type="button"
                  aria-label="Toggle subtitles"
                  onClick={() => setShowSubtitles((s) => !s)}
                  className="flex h-7 items-center gap-1 rounded-md px-2 text-[11px] hover:bg-white/10"
                >
                  <Subtitles className="h-3.5 w-3.5" />
                  <span>CC</span>
                </button>
              </div>
            </main>

            {/* Right: Custom Script Segments */}
            <section className="flex min-h-0 flex-col border-l border-[var(--hairline)] bg-[var(--l1-panel)]">
              <div className="flex h-10 shrink-0 items-center justify-between border-b border-[var(--hairline)] px-4">
                <span className="text-[13px] font-semibold">
                  Segments ({project.segments.length})
                </span>
                <button
                  type="button"
                  aria-label="Add segment"
                  onClick={addSegment}
                  className="flex h-6 w-6 items-center justify-center rounded-md border border-[var(--control-border)] bg-[var(--l2-surface)] hover:bg-[var(--l3-active)]"
                >
                  <Plus className="h-3.5 w-3.5" />
                </button>
              </div>
              <div className="flex-1 min-h-0 space-y-2.5 overflow-y-auto p-3">
                {project.segments.map((seg, idx) => (
                  <div
                    key={seg.sequenceIndex}
                    className={`rounded-xl border p-3 ${
                      idx === selectedIdx
                        ? "border-[var(--accent)] bg-[var(--l2-surface)]"
                        : "border-[var(--hairline)] bg-[var(--l1-panel)]"
                    }`}
                  >
                    <div className="mb-1.5 flex items-center justify-between font-mono-tc text-[11px]">
                      <button
                        type="button"
                        onClick={() => selectSegmentAndSeek(idx)}
                        className="font-medium text-[var(--text-primary)]"
                      >
                        #{seg.sequenceIndex} • {formatTimecode(seg.sourceStartMs).slice(0, 8)}
                      </button>
                      {project.segments.length > 1 && (
                        <button
                          type="button"
                          aria-label={`Delete segment ${seg.sequenceIndex}`}
                          onClick={() => removeSegment(idx)}
                          className="text-[var(--text-muted)] hover:text-[var(--accent)]"
                        >
                          <Trash2 className="h-3.5 w-3.5" />
                        </button>
                      )}
                    </div>
                    <textarea
                      rows={3}
                      value={seg.narrationText}
                      onFocus={() => selectSegmentAndSeek(idx)}
                      onChange={(e) =>
                        setProject((prev) => ({
                          ...prev,
                          segments: prev.segments.map((s, i) =>
                            i === idx ? { ...s, narrationText: e.target.value } : s,
                          ),
                        }))
                      }
                      className="myanmar-prose w-full resize-none rounded-lg bg-[var(--l0-canvas)] p-2 text-[13px] focus:outline-none"
                    />
                  </div>
                ))}
              </div>
            </section>
          </div>

          <TimelinePanel
            segments={project.segments}
            selectedIdx={selectedIdx}
            maxClipMs={project.maxClipMs}
            alternateHorizontalFlip={project.alternateHorizontalFlip}
            playheadMs={playheadMs}
            totalOutputMs={totalOutputMs}
            onSelectSegment={selectSegmentAndSeek}
            onScrub={setPlayheadMs}
          />
        </>
      )}
      <AssistantDrawer
        open={assistantOpen}
        movieLoaded={hasMovie}
        movieDurationMs={project.sourceDurationMs}
        currentPartCount={partCount}
        outputFolder={outputFolder}
        movieTitle={project.title}
        onClose={() => setAssistantOpen(false)}
        onApproveAction={handleApproveAssistantAction}
      />
    </div>
  );
}
