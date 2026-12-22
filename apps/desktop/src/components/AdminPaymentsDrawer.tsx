import { useState } from "react";
import { Check, ReceiptText, X } from "lucide-react";

import type { PendingPayment } from "../api";

interface AdminPaymentsDrawerProps {
  open: boolean;
  payments: readonly PendingPayment[];
  onClose: () => void;
  onDecide: (paymentId: string, approve: boolean, note: string) => Promise<void>;
}

export function AdminPaymentsDrawer({
  open,
  payments,
  onClose,
  onDecide,
}: AdminPaymentsDrawerProps) {
  const [noteById, setNoteById] = useState<Record<string, string>>({});
  const [busyId, setBusyId] = useState<string | null>(null);

  if (!open) return null;

  async function submit(paymentId: string, approve: boolean) {
    setBusyId(paymentId);
    try {
      const note = noteById[paymentId]?.trim() || (approve ? "Slip verified" : "Invalid slip");
      await onDecide(paymentId, approve, note);
    } finally {
      setBusyId(null);
    }
  }

  return (
    <div
      role="dialog"
      aria-modal="true"
      aria-label="Admin Local QR Payment Verification"
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/60 p-4"
      onClick={onClose}
    >
      <div
        onClick={(e) => e.stopPropagation()}
        className="flex max-h-[90dvh] w-full max-w-2xl flex-col rounded-2xl border border-[var(--control-border)] bg-[var(--l1-panel)] shadow-2xl"
      >
        <div className="flex shrink-0 items-center justify-between border-b border-[var(--hairline)] px-4 py-3">
          <div className="flex items-center gap-2 text-sm font-semibold">
            <ReceiptText className="h-4 w-4 text-[var(--accent)]" />
            <span>Local QR Slip Verification Queue ({payments.length})</span>
          </div>
          <button
            type="button"
            onClick={onClose}
            className="rounded-md px-2 py-1 text-xs text-[var(--text-secondary)] hover:text-[var(--text-primary)] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)]"
          >
            Close
          </button>
        </div>

        <div className="flex-1 min-h-0 space-y-3 overflow-y-auto overscroll-contain p-4">
          {payments.length === 0 ? (
            <p className="py-8 text-center text-sm text-[var(--text-secondary)]">
              No pending KBZPay / WavePay / Bank QR slips awaiting review.
            </p>
          ) : (
            payments.map((p) => (
              <div
                key={p.id}
                className="rounded-xl border border-[var(--hairline)] bg-[var(--l2-surface)] p-3"
              >
                <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                  <span className="font-mono-tc font-semibold">
                    {p.payment_method.toUpperCase()} • {p.amount_minor.toLocaleString()} {p.currency}
                  </span>
                  <span className="font-mono-tc text-[var(--text-secondary)]">
                    +{p.grant_credits} Credits
                  </span>
                </div>
                <p className="mt-1 truncate font-mono-tc text-xs text-[var(--text-secondary)]">
                  Slip: {p.slip_object_key}
                </p>

                <div className="mt-3 flex flex-col gap-2 sm:flex-row">
                  <input
                    type="text"
                    placeholder="Audit note (e.g. KBZPay Ref verified)"
                    value={noteById[p.id] ?? ""}
                    onChange={(e) =>
                      setNoteById((prev) => ({ ...prev, [p.id]: e.target.value }))
                    }
                    className="h-9 flex-1 rounded-lg border border-[var(--control-border)] bg-[var(--l0-canvas)] px-3 text-xs focus:border-[var(--accent)] focus:outline-none"
                  />
                  <div className="flex gap-2">
                    <button
                      type="button"
                      disabled={busyId === p.id}
                      onClick={() => void submit(p.id, true)}
                      className="flex h-9 items-center gap-1 rounded-lg bg-[var(--accent)] px-3 text-xs font-medium text-white hover:bg-[var(--accent-hover)] disabled:opacity-50"
                    >
                      <Check className="h-3.5 w-3.5" />
                      <span>Approve</span>
                    </button>
                    <button
                      type="button"
                      disabled={busyId === p.id}
                      onClick={() => void submit(p.id, false)}
                      className="flex h-9 items-center gap-1 rounded-lg border border-[var(--control-border)] bg-[var(--l1-panel)] px-3 text-xs text-[var(--text-secondary)] hover:text-[var(--text-primary)] disabled:opacity-50"
                    >
                      <X className="h-3.5 w-3.5" />
                      <span>Reject</span>
                    </button>
                  </div>
                </div>
              </div>
            ))
          )}
        </div>
      </div>
    </div>
  );
}
