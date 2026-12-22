import "@testing-library/jest-dom/vitest";
import { cleanup, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AssistantDrawer } from "./AssistantDrawer";
import * as api from "../api";

describe("AssistantDrawer — Accessibility, HITL Confirmation & Double-Submit Guard", () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it("does not render dialog when closed and closes on Escape key when open", async () => {
    const onClose = vi.fn();
    const onApprove = vi.fn();
    const { rerender } = render(
      <AssistantDrawer
        open={false}
        movieLoaded={true}
        movieDurationMs={7_200_000}
        currentPartCount={10}
        onClose={onClose}
        onApproveAction={onApprove}
      />,
    );
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();

    rerender(
      <AssistantDrawer
        open={true}
        movieLoaded={true}
        movieDurationMs={7_200_000}
        currentPartCount={10}
        onClose={onClose}
        onApproveAction={onApprove}
      />,
    );
    expect(screen.getByRole("dialog", { name: "RecapStudio AI Assistant" })).toBeInTheDocument();

    const user = userEvent.setup();
    await user.keyboard("{Escape}");
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it("renders Tier 3 HITL confirmation card, never auto-commits, and applies only on Approve", async () => {
    const mockAction: api.PendingRecapAction = {
      action_id: "act_1700000000",
      action_type: "configure_recap",
      summary: "10 ပိုင်း • 9:16 • 720p (အတည်ပြုပြီးတာနဲ့ Export စတင်မည်)",
      part_count: 10,
      aspect_ratio: "9:16",
      resolution: "720p",
      voice_name: "Kore",
      auto_start_export: true,
      expires_at_unix: 1_900_000_000,
    };

    const querySpy = vi.spyOn(api, "queryRecapAssistant").mockResolvedValue({
      tier: "agent",
      message: "အောက်ပါ Recap Settings တွေကို ပြင်ဆင်ဖို့ အသင့်ဖြစ်ပါပြီ။",
      domain: "recap_automation",
      confidence: 0.94,
      sources: [{ id: "tool-configure-recap", title: "Recap Automation Tool (HITL)" }],
      pending_action: mockAction,
      meta: {
        latency_ms: 2,
        tokens_used: 0,
        route_reason: "tier3_hitl_action",
        okf_score: 0,
        chunks_retrieved: 0,
        tools_called: ["configure_recap"],
      },
    });

    const onClose = vi.fn();
    const onApprove = vi.fn();
    render(
      <AssistantDrawer
        open={true}
        movieLoaded={true}
        movieDurationMs={7_200_000}
        currentPartCount={2}
        onClose={onClose}
        onApproveAction={onApprove}
      />,
    );

    const user = userEvent.setup();
    const input = screen.getByRole("textbox", { name: "Ask Recap Assistant" });
    await user.type(input, "၁၀ ပိုင်း 9:16 720p ထုတ်ပေး{Enter}");

    await waitFor(() => {
      expect(screen.getByText(mockAction.summary)).toBeInTheDocument();
    });
    expect(querySpy).toHaveBeenCalledTimes(1);
    // Strict HITL invariant: action must NOT fire before explicit user approval
    expect(onApprove).not.toHaveBeenCalled();

    await user.click(screen.getByRole("button", { name: "Approve & Apply" }));
    expect(onApprove).toHaveBeenCalledWith(mockAction);
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it("handles Cancel on HITL card and recovers cleanly from backend errors", async () => {
    const mockAction: api.PendingRecapAction = {
      action_id: "act_cancel_1",
      action_type: "configure_recap",
      summary: "9 parts • 16:9 • 1080p",
      part_count: 9,
      aspect_ratio: "16:9",
      resolution: "1080p",
      voice_name: null,
      auto_start_export: false,
      expires_at_unix: 1_900_000_000,
    };

    vi.spyOn(api, "queryRecapAssistant")
      .mockResolvedValueOnce({
        tier: "agent",
        message: "Prepared config",
        domain: "recap_automation",
        confidence: 0.94,
        sources: [],
        pending_action: mockAction,
        meta: {
          latency_ms: 1,
          tokens_used: 0,
          route_reason: "tier3_hitl_action",
          okf_score: 0,
          chunks_retrieved: 0,
          tools_called: ["configure_recap"],
        },
      })
      .mockRejectedValueOnce(new Error("Simulated offline bridge error"));

    const onClose = vi.fn();
    const onApprove = vi.fn();
    render(
      <AssistantDrawer
        open={true}
        movieLoaded={false}
        movieDurationMs={0}
        currentPartCount={10}
        onClose={onClose}
        onApproveAction={onApprove}
      />,
    );

    const user = userEvent.setup();
    const input = screen.getByRole("textbox", { name: "Ask Recap Assistant" });
    await user.type(input, "Split into 9 parts 16:9 1080p{Enter}");

    await waitFor(() => {
      expect(screen.getByRole("button", { name: "Cancel" })).toBeInTheDocument();
    });
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    expect(onApprove).not.toHaveBeenCalled();
    expect(screen.getByText("Canceled")).toBeInTheDocument();

    // Error recovery: second query rejects -> displays error message cleanly without crashing
    await user.type(input, "trigger error{Enter}");
    await waitFor(() => {
      expect(screen.getByText("Simulated offline bridge error")).toBeInTheDocument();
    });
  });

  it("disables submit button while a request is in flight (double-submit guard)", async () => {
    let resolvePending: ((val: api.AssistantResponse) => void) | undefined;
    const pendingPromise = new Promise<api.AssistantResponse>((resolve) => {
      resolvePending = resolve;
    });
    const querySpy = vi.spyOn(api, "queryRecapAssistant").mockReturnValue(pendingPromise);

    render(
      <AssistantDrawer
        open={true}
        movieLoaded={true}
        movieDurationMs={3_600_000}
        currentPartCount={5}
        onClose={vi.fn()}
        onApproveAction={vi.fn()}
      />,
    );

    const user = userEvent.setup();
    const input = screen.getByRole("textbox", { name: "Ask Recap Assistant" });
    const sendBtn = screen.getByRole("button", { name: "Send message" });

    await user.type(input, "720p vs 1080p");
    await user.click(sendBtn);

    expect(sendBtn).toBeDisabled();
    await user.click(sendBtn);
    expect(querySpy).toHaveBeenCalledTimes(1);

    resolvePending?.({
      tier: "okf",
      message: "720p is default",
      domain: "export",
      confidence: 0.9,
      sources: [],
      pending_action: null,
      meta: {
        latency_ms: 1,
        tokens_used: 0,
        route_reason: "tier1_okf_direct",
        okf_score: 0.9,
        chunks_retrieved: 0,
        tools_called: [],
      },
    });

    await waitFor(() => {
      expect(sendBtn).not.toBeDisabled();
    });
  });

  it("blocks expired HITL actions (>300s TTL) and renders citation source chips", async () => {
    const expiredAction: api.PendingRecapAction = {
      action_id: "act_expired",
      action_type: "configure_recap",
      summary: "5 parts • Viral Highlights",
      part_count: 5,
      aspect_ratio: "9:16",
      resolution: "720p",
      voice_name: "Kore",
      recap_mode: "condensed_highlights",
      enable_part_badge: false,
      auto_start_export: true,
      expires_at_unix: 1_000_000, // expired in the past
    };

    vi.spyOn(api, "queryRecapAssistant").mockResolvedValue({
      tier: "agent",
      message: "Prepared highlights config",
      domain: "recap_automation",
      confidence: 0.94,
      sources: [{ id: "okf:export-002", title: "Full Part vs Viral Highlights" }],
      pending_action: expiredAction,
      meta: {
        latency_ms: 1,
        tokens_used: 0,
        route_reason: "tier3_hitl_action",
        okf_score: 0.5,
        chunks_retrieved: 0,
        tools_called: ["configure_recap"],
      },
    });

    const onApprove = vi.fn();
    render(
      <AssistantDrawer
        open={true}
        movieLoaded={true}
        movieDurationMs={3_600_000}
        currentPartCount={10}
        onClose={vi.fn()}
        onApproveAction={onApprove}
      />,
    );

    const user = userEvent.setup();
    const input = screen.getByRole("textbox", { name: "Ask Recap Assistant" });
    await user.type(input, "5 parts viral highlights{Enter}");

    await waitFor(() => {
      expect(screen.getByText("Full Part vs Viral Highlights")).toBeInTheDocument();
    });

    await user.click(screen.getByRole("button", { name: "Approve & Apply" }));
    expect(onApprove).not.toHaveBeenCalled();
    expect(screen.getByText(/Expired/i)).toBeInTheDocument();
  });
});
