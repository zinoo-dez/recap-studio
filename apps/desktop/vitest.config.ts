import { defineConfig } from "vitest/config";
import react from "@vitejs/plugin-react";

export default defineConfig({
  plugins: [react()],
  test: {
    environment: "jsdom",
    globals: false,
    maxWorkers: 2,
    include: ["src/**/*.test.{ts,tsx}"],
  },
});
