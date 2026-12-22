import { useEffect, useRef, useState } from "react";
import { Check, MessageSquare, Send, Terminal, X } from "lucide-react";

import {
  queryRecapAssistant,
  type AssistantResponse,
  type PendingRecapAction,
} from "../api";

interface AssistantDrawerProps {
  open: boolean;
  movieLoaded: boolean;
  movieDurationMs: number;
  currentPartCount: number;
  outputFolder?: string;
  movieTitle?: string;
  onClose: () => void;
  onApproveAction: (action: PendingRecapAction) => void;
}

interface ChatTurn {
  id: number;
  role: "user" | "assistant";
  text: string;
  tier?: string;
  sources?: Array<{ id: string; title: string }>;
  pendingAction?: PendingRecapAction | null;
  actionHandled?: "approved" | "canceled" | "expired";
}

const SUGGESTIONS = [
  "၁၀ ပိုင်း 9:16 720p မိန်းကလေးအသံနဲ့ ထုတ်ပေး",
  "720p နဲ့ 1080p ဘာကွာလဲ",
  "Copyright strike မထိအောင် ဘယ်လိုလုပ်ထားလဲ",
] as const;

export function AssistantDrawer({
  open,
  movieLoaded,
  movieDurationMs,
  currentPartCount,
  outputFolder,
  movieTitle,
  onClose,
  onApproveAction,
}: AssistantDrawerProps) {
  const [input, setInput] = useState("");
  const [isSending, setIsSending] = useState(false);
  const nextIdRef = useRef(2);
  const [turns, setTurns] = useState<ChatTurn[]>([
    {
      id: 1,
      role: "assistant",
      tier: "okf",
      text: "မင်္ဂလာပါ! ဥပမာ '၁၀ ပိုင်း 9:16 720p မိန်းကလေးအသံနဲ့ ထုတ်ပေး' လို့ ပြောပြီး တိုက်ရိုက်ခိုင်းနိုင်ပါတယ်။",
    },
  ]);

  useEffect(() => {
    if (!open) return;
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        onClose();
      }
    };
    window.addEventListener("keydown", handleKeyDown);
    return () => window.removeEventListener("keydown", handleKeyDown);
  }, [open, onClose]);

  if (!open) return null;

  async function sendQuery(rawText: string) {
    const query = rawText.trim();
    if (!query || isSending) return;
    setIsSending(true);
    setInput("");
    const userTurnId = nextIdRef.current++;
    const assistantTurnId = nextIdRef.current++;
    setTurns((prev) => [...prev, { id: userTurnId, role: "user", text: query }]);

    try {
      const res: AssistantResponse = await queryRecapAssistant({
        query,
        movie_loaded: movieLoaded,
        movie_duration_ms: movieDurationMs,
        current_part_count: currentPartCount,
        output_folder: outputFolder || null,
        movie_title: movieTitle || null,
      });
      setTurns((prev) => [
        ...prev,
        {
          id: assistantTurnId,
          role: "assistant",
          text: res.message,
          tier: res.tier,
          sources: res.sources,
          pendingAction: res.pending_action,
        },
      ]);
    } catch (err) {
      setTurns((prev) => [
        ...prev,
        {
          id: assistantTurnId,
          role: "assistant",
          tier: "okf_fallback",
          text: err instanceof Error ? err.message : String(err),
        },
      ]);
    } finally {
      setIsSending(false);
    }
  }

  function handleActionDecision(turnId: number, action: PendingRecapAction, approve: boolean) {
    const nowUnix = Math.floor(Date.now() / 1000);
    if (approve && action.expires_at_unix > 0 && nowUnix > action.expires_at_unix) {
      setTurns((prev) =>
        prev.map((t) => (t.id === turnId ? { ...t, actionHandled: "expired" } : t)),
      );
      return;
    }
    setTurns((prev) =>
      prev.map((t) =>
        t.id === turnId
          ? { ...t, actionHandled: approve ? "approved" : "canceled" }
          : t,
      ),
    );
    if (approve) {
      onApproveAction(action);
      onClose();
    }
  }

  return (
    <div
      role="dialog"
      aria-modal="true"
      aria-label="RecapStudio AI Assistant"
      className="fixed inset-0 z-50 flex items-center justify-end bg-black/55 p-4"
      onClick={onClose}
    >
      <div
        onClick={(e) => e.stopPropagation()}
        className="flex h-[min(640px,90dvh)] w-full max-w-md flex-col rounded-2xl border border-[var(--control-border)] bg-[var(--l1-panel)] shadow-2xl"
      >
        <div className="flex shrink-0 items-center justify-between border-b border-[var(--hairline)] px-4 py-3">
          <div className="flex items-center gap-2 text-[13px] font-semibold">
            <MessageSquare className="h-4 w-4 text-[var(--accent)]" />
            <span>Recap Assistant (OKF + HITL)</span>
          </div>
          <button
            type="button"
            aria-label="Close assistant"
            onClick={onClose}
            className="flex h-7 w-7 items-center justify-center rounded-md text-[var(--text-muted)] hover:bg-[var(--l2-surface)] hover:text-[var(--text-primary)]"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        {/* Scrollable Chat Transcript */}
        <div className="flex-1 min-h-0 space-y-3 overflow-y-auto overscroll-contain p-4">
          {turns.map((turn) => (
            <div
              key={turn.id}
              className={`flex flex-col gap-2 ${turn.role === "user" ? "items-end" : "items-start"}`}
            >
              <div
                className={`max-w-[90%] rounded-xl px-3.5 py-2.5 text-[13px] myanmar-prose ${
                  turn.role === "user"
                    ? "bg-[var(--accent)] text-white"
                    : "border border-[var(--hairline)] bg-[var(--l2-surface)] text-[var(--text-primary)]"
                }`}
              >
                {turn.text}
                {turn.sources && turn.sources.length > 0 && turn.role === "assistant" && (
                  <div className="mt-2 flex flex-wrap gap-1">
                    {turn.sources.map((src) => (
                      <span
                        key={src.id}
                        className="rounded border border-[var(--hairline)] bg-[var(--l1-panel)] px-1.5 py-0.5 font-mono-tc text-[10px] text-[var(--text-secondary)]"
                      >
                        {src.title}
                      </span>
                    ))}
                  </div>
                )}
                {turn.tier && turn.role === "assistant" && (
                  <div className="mt-1.5 font-mono-tc text-[10px] text-[var(--text-muted)]">
                    tier: {turn.tier}
                  </div>
                )}
              </div>

              {/* Tier 3 Human-in-the-Loop Confirmation Card */}
              {turn.pendingAction && (
                <div className="w-[90%] rounded-xl border border-[var(--control-border)] bg-[var(--l0-canvas)] p-3">
                  <div className="flex items-center gap-1.5 text-[11px] font-semibold text-[var(--text-primary)]">
                    <Terminal className="h-3.5 w-3.5 text-[var(--accent)]" />
                    <span>Confirm Action</span>
                  </div>
                  <p className="mt-1 myanmar-prose font-mono-tc text-[12px] text-[var(--text-secondary)]">
                    {turn.pendingAction.summary}
                  </p>
                  {turn.actionHandled ? (
                    <p className="mt-2 font-mono-tc text-[11px] text-[var(--text-muted)]">
                      {turn.actionHandled === "approved"
                        ? "Applied"
                        : turn.actionHandled === "expired"
                          ? "Expired — please re-issue request"
                          : "Canceled"}
                    </p>
                  ) : (
                    <div className="mt-2.5 flex gap-2">
                      <button
                        type="button"
                        onClick={() =>
                          turn.pendingAction &&
                          handleActionDecision(turn.id, turn.pendingAction, true)
                        }
                        className="flex h-8 items-center gap-1 rounded-lg bg-[var(--accent)] px-3 text-[12px] font-medium text-white hover:bg-[var(--accent-hover)]"
                      >
                        <Check className="h-3.5 w-3.5" />
                        <span>Approve & Apply</span>
                      </button>
                      <button
                        type="button"
                        onClick={() =>
                          turn.pendingAction &&
                          handleActionDecision(turn.id, turn.pendingAction, false)
                        }
                        className="h-8 rounded-lg border border-[var(--control-border)] px-3 text-[12px] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                      >
                        Cancel
                      </button>
                    </div>
                  )}
                </div>
              )}
            </div>
          ))}

          {/* Quick Prompt Chips */}
          <div className="flex flex-wrap gap-1.5 pt-1">
            {SUGGESTIONS.map((s) => (
              <button
                key={s}
                type="button"
                disabled={isSending}
                onClick={() => void sendQuery(s)}
                className="rounded-lg border border-[var(--hairline)] bg-[var(--l2-surface)] px-2.5 py-1.5 text-left text-[11px] text-[var(--text-secondary)] hover:bg-[var(--l3-active)] hover:text-[var(--text-primary)] disabled:opacity-50"
              >
                {s}
              </button>
            ))}
          </div>
        </div>

        {/* Input Form */}
        <form
          onSubmit={(e) => {
            e.preventDefault();
            void sendQuery(input);
          }}
          className="flex shrink-0 items-center gap-2 border-t border-[var(--hairline)] p-3"
        >
          <input
            type="text"
            aria-label="Ask Recap Assistant"
            value={input}
            disabled={isSending}
            onChange={(e) => setInput(e.target.value)}
            placeholder="မြန်မာလို သို့မဟုတ် English လို မေးပါ..."
            className="h-9 flex-1 rounded-lg border border-[var(--control-border)] bg-[var(--l0-canvas)] px-3 text-[13px] text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none disabled:opacity-60"
          />
          <button
            type="submit"
            disabled={isSending}
            aria-label="Send message"
            className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-[var(--accent)] text-white hover:bg-[var(--accent-hover)] disabled:opacity-50"
          >
            <Send className="h-4 w-4" />
          </button>
        </form>
      </div>
    </div>
  );
}
