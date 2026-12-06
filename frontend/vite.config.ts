import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    // Same-origin in development: no CORS configuration needed on the API. Through the
    // gateway (:8000), as in production, so rate limits and request IDs behave the same.
    // The workflow engine under /wf, as nginx serves it in the container.
    proxy: {
      "/api": "http://localhost:8000",
      "/wf": { target: "http://localhost:8090", rewrite: (path) => path.replace(/^\/wf/, "") },
      "/lb": { target: "http://localhost:8095", rewrite: (path) => path.replace(/^\/lb/, "") },
    },
  },
  test: {
    environment: "jsdom",
  },
});
