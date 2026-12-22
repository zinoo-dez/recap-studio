import "@testing-library/jest-dom/vitest";
import { cleanup, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it } from "vitest";

import { App } from "./App";

describe("App — Zero-Knowledge Shell, Accessibility & Assistant Integration", () => {
  afterEach(() => {
    cleanup();
  });

  it("renders Zero-Knowledge drop zone on initial load with accessible controls", () => {
    render(<App />);

    expect(screen.getByText("RecapStudio")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /AI Assistant/i })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /Toggle color theme/i })).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "ဇာတ်ကားဗီဒီယို ထည့်ပါ" })).toBeInTheDocument();
    expect(screen.getByText("Choose Video")).toBeInTheDocument();
    expect(screen.getByLabelText(/YouTube Link/i)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Load" })).toBeDisabled();
  });

  it("rejects non-YouTube URLs in the YouTube link input cleanly", async () => {
    render(<App />);
    const user = userEvent.setup();
    const urlInput = screen.getByLabelText(/YouTube Link/i);
    await user.type(urlInput, "https://evil.example/video.mp4");
    await user.click(screen.getByRole("button", { name: "Load" }));
    expect(screen.getByRole("alert")).toHaveTextContent(/youtube\.com/i);
  });

  it("opens and closes the AI Assistant drawer via accessible button and Escape key", async () => {
    render(<App />);
    const user = userEvent.setup();

    await user.click(screen.getByRole("button", { name: /AI Assistant/i }));
    expect(screen.getByRole("dialog", { name: "RecapStudio AI Assistant" })).toBeInTheDocument();

    await user.keyboard("{Escape}");
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });

  it("toggles Dark/Light theme class on document root cleanly", async () => {
    render(<App />);
    const user = userEvent.setup();

    expect(document.documentElement.classList.contains("dark")).toBe(true);
    await user.click(screen.getByRole("button", { name: /Toggle color theme/i }));
    expect(document.documentElement.classList.contains("dark")).toBe(false);
    await user.click(screen.getByRole("button", { name: /Toggle color theme/i }));
    expect(document.documentElement.classList.contains("dark")).toBe(true);
  });
});
