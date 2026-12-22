import { AudioWaveform, Film, Layers, Scissors, Subtitles } from "lucide-react";

import { formatTimecode, type RecapSegment } from "../schemas";

interface TimelinePanelProps {
  segments: readonly RecapSegment[];
  selectedIdx: number;
  maxClipMs: number;
  alternateHorizontalFlip: boolean;
  playheadMs: number;
  totalOutputMs: number;
  onSelectSegment: (idx: number) => void;
  onScrub: (ms: number) => void;
}

const WAVEFORM_HEIGHTS = [28, 52, 74, 42, 86, 60, 34, 78, 92, 48, 66, 38, 82, 54, 40, 70];

export function TimelinePanel({
  segments,
  selectedIdx,
  maxClipMs,
  alternateHorizontalFlip,
  playheadMs,
  totalOutputMs,
  onSelectSegment,
  onScrub,
}: TimelinePanelProps) {
  const safeTotal = Math.max(1, totalOutputMs);
  const playheadPct = Math.min(100, Math.max(0, (playheadMs / safeTotal) * 100));

  const rulerTicks = [0, 0.2, 0.4, 0.6, 0.8, 1].map((ratio) => ({
    pct: ratio * 100,
    label: formatTimecode(Math.round(safeTotal * ratio)).slice(3, 8),
  }));

  function handleRulerClick(e: React.MouseEvent<HTMLDivElement>) {
    const rect = e.currentTarget.getBoundingClientRect();
    const ratio = Math.min(1, Math.max(0, (e.clientX - rect.left) / rect.width));
    const targetMs = Math.round(safeTotal * ratio);
    onScrub(targetMs);

    // Select matching segment under playhead
    let cursor = 0;
    for (let i = 0; i < segments.length; i++) {
      const seg = segments[i];
      if (!seg) continue;
      if (targetMs >= cursor && targetMs <= cursor + seg.ttsDurationMs) {
        onSelectSegment(i);
        break;
      }
      cursor += seg.ttsDurationMs;
    }
  }

  let runningCutCounter = 0;

  return (
    <section
      aria-label="Multi-Track Timeline"
      className="flex h-[204px] shrink-0 flex-col border-t border-[var(--hairline)] bg-[var(--l1-panel)] select-none"
    >
      {/* Timeline Toolbar */}
      <div className="flex h-8 shrink-0 items-center justify-between border-b border-[var(--hairline)] px-3">
        <div className="flex items-center gap-3 text-[12px]">
          <span className="flex items-center gap-1.5 font-medium text-[var(--text-primary)]">
            <Layers className="h-3.5 w-3.5 text-[var(--accent)]" />
            <span>Virtual Timeline</span>
          </span>
          <span className="text-[var(--text-muted)]">•</span>
          <span className="font-mono-tc text-[11px] text-[var(--text-secondary)]">
            0 Temp Files (Non-Destructive EDL)
          </span>
        </div>
        <div className="flex items-center gap-3 font-mono-tc text-[11px] text-[var(--text-secondary)]">
          <span>
            Playhead <strong className="text-[var(--text-primary)]">{formatTimecode(playheadMs)}</strong>
          </span>
          <span className="text-[var(--text-muted)]">/</span>
          <span>{formatTimecode(totalOutputMs)}</span>
        </div>
      </div>

      {/* Ruler + Tracks */}
      <div className="grid min-h-0 flex-1 grid-cols-[120px_1fr]">
        {/* Left Track Headers */}
        <div className="flex flex-col border-r border-[var(--hairline)] bg-[var(--l0-canvas)]">
          <div className="flex h-6 items-center px-3 font-mono-tc text-[10px] text-[var(--text-muted)] border-b border-[var(--hairline)]">
            TIMECODE
          </div>
          <div className="flex flex-1 items-center gap-2 border-b border-[var(--hairline)] px-3 text-[11px] font-medium text-[var(--text-secondary)]">
            <Film className="h-3.5 w-3.5 text-[var(--accent)]" />
            <span>V1 • 4K Cuts</span>
          </div>
          <div className="flex flex-1 items-center gap-2 border-b border-[var(--hairline)] px-3 text-[11px] font-medium text-[var(--text-secondary)]">
            <AudioWaveform className="h-3.5 w-3.5 text-emerald-500" />
            <span>A1 • TTS</span>
          </div>
          <div className="flex flex-1 items-center gap-2 px-3 text-[11px] font-medium text-[var(--text-secondary)]">
            <Subtitles className="h-3.5 w-3.5 text-amber-500" />
            <span>T1 • Sub</span>
          </div>
        </div>

        {/* Right Interactive Multi-Track Canvas */}
        <div className="relative flex flex-col overflow-hidden bg-[var(--l0-canvas)]">
          {/* Scrubbable Timecode Ruler */}
          <div
            onClick={handleRulerClick}
            className="relative h-6 cursor-pointer border-b border-[var(--hairline)] bg-[var(--l1-panel)]"
          >
            {rulerTicks.map((tick, tIdx) => {
              const isFirst = tIdx === 0;
              const isLast = tIdx === rulerTicks.length - 1;
              const posClass = isFirst
                ? "left-2 items-start"
                : isLast
                  ? "right-2 items-end"
                  : "-translate-x-1/2 items-center";
              return (
                <div
                  key={tick.pct}
                  style={isFirst || isLast ? undefined : { left: `${tick.pct}%` }}
                  className={`absolute top-0 bottom-0 flex flex-col justify-end pb-0.5 ${posClass}`}
                >
                  <span className="font-mono-tc text-[10px] text-[var(--text-muted)]">
                    {tick.label}
                  </span>
                  <span className="h-1.5 w-px bg-[var(--control-border)]" />
                </div>
              );
            })}
          </div>

          {/* V1 Track: Copyright-Safe Micro-Cuts */}
          <div className="flex flex-1 items-stretch gap-1 border-b border-[var(--hairline)] p-1">
            {segments.map((seg, idx) => {
              const widthPct = (seg.ttsDurationMs / safeTotal) * 100;
              const cutCount = Math.max(1, Math.ceil(seg.ttsDurationMs / maxClipMs));
              const isSelected = idx === selectedIdx;
              const startCutNum = runningCutCounter;
              runningCutCounter += cutCount;

              return (
                <button
                  key={seg.sequenceIndex}
                  type="button"
                  onClick={() => onSelectSegment(idx)}
                  style={{ width: `${widthPct}%` }}
                  className={`group flex h-full min-w-0 overflow-hidden rounded-md border text-left transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)] ${
                    isSelected
                      ? "border-[var(--accent)] bg-[var(--track-v1)]"
                      : "border-[var(--track-v1-border)] bg-[var(--l2-surface)] hover:bg-[var(--track-v1)]"
                  }`}
                >
                  {Array.from({ length: cutCount }).map((_, cIdx) => {
                    const isFlipped = alternateHorizontalFlip && (startCutNum + cIdx) % 2 === 1;
                    return (
                      <div
                        key={cIdx}
                        className={`flex h-full flex-1 flex-col justify-between px-1.5 py-1 ${
                          cIdx > 0 ? "border-l border-dashed border-[var(--track-v1-border)]" : ""
                        }`}
                      >
                        <div className="flex items-center justify-between gap-1 text-[10px] font-mono-tc">
                          <span className="truncate font-medium text-[var(--text-primary)]">
                            S{seg.sequenceIndex}.{cIdx + 1}
                          </span>
                          {isFlipped && (
                            <span className="rounded bg-[var(--l1-panel)] px-1 text-[9px] text-[var(--text-secondary)]">
                              FLIP
                            </span>
                          )}
                        </div>
                        <div className="flex items-center gap-1 text-[9px] text-[var(--text-muted)]">
                          <Scissors className="h-2.5 w-2.5 shrink-0" />
                          <span className="truncate font-mono-tc">
                            {(seg.ttsDurationMs / cutCount / 1000).toFixed(1)}s
                          </span>
                        </div>
                      </div>
                    );
                  })}
                </button>
              );
            })}
          </div>

          {/* A1 Track: Burmese TTS Waveform */}
          <div className="flex flex-1 items-stretch gap-1 border-b border-[var(--hairline)] p-1">
            {segments.map((seg, idx) => {
              const widthPct = (seg.ttsDurationMs / safeTotal) * 100;
              const isSelected = idx === selectedIdx;
              return (
                <button
                  key={seg.sequenceIndex}
                  type="button"
                  onClick={() => onSelectSegment(idx)}
                  style={{ width: `${widthPct}%` }}
                  className={`flex h-full min-w-0 flex-col justify-between overflow-hidden rounded-md border px-2 py-1 text-left transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)] ${
                    isSelected
                      ? "border-emerald-400 bg-[var(--track-a1)]"
                      : "border-[var(--track-a1-border)] bg-[var(--l2-surface)] hover:bg-[var(--track-a1)]"
                  }`}
                >
                  <span className="truncate font-mono-tc text-[9px] font-medium text-[var(--text-primary)]">
                    MY TTS • {(seg.ttsDurationMs / 1000).toFixed(1)}s
                  </span>
                  <div className="flex h-3.5 w-full items-end gap-[2px] opacity-85">
                    {WAVEFORM_HEIGHTS.map((h, bIdx) => (
                      <span
                        key={bIdx}
                        style={{ height: `${h}%` }}
                        className="flex-1 rounded-[1px] bg-emerald-500/75"
                      />
                    ))}
                  </div>
                </button>
              );
            })}
          </div>

          {/* T1 Track: Myanmar Subtitles */}
          <div className="flex flex-1 items-stretch gap-1 p-1">
            {segments.map((seg, idx) => {
              const widthPct = (seg.ttsDurationMs / safeTotal) * 100;
              const isSelected = idx === selectedIdx;
              return (
                <button
                  key={seg.sequenceIndex}
                  type="button"
                  onClick={() => onSelectSegment(idx)}
                  style={{ width: `${widthPct}%` }}
                  className={`flex h-full min-w-0 items-center overflow-hidden rounded-md border px-2 text-left transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)] ${
                    isSelected
                      ? "border-amber-400 bg-[var(--track-t1)]"
                      : "border-[var(--track-t1-border)] bg-[var(--l2-surface)] hover:bg-[var(--track-t1)]"
                  }`}
                >
                  <span className="truncate text-[11px] text-[var(--text-primary)]">
                    {seg.narrationText}
                  </span>
                </button>
              );
            })}
          </div>

          {/* Vertical Studio Crimson Playhead Needle */}
          <div
            style={{ left: `clamp(6px, ${playheadPct}%, calc(100% - 6px))` }}
            className="pointer-events-none absolute top-0 bottom-0 z-20 -translate-x-1/2"
          >
            <div className="mx-auto h-2.5 w-2.5 rounded-b-[3px] bg-[var(--accent)]" />
            <div className="mx-auto h-full w-[1.5px] bg-[var(--accent)]" />
          </div>
        </div>
      </div>
    </section>
  );
}
