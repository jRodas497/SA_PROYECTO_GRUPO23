import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

// Dirección de la fachada (Envoy) para desarrollo. En producción no hace falta: Traefik publica la fachada en el mismo
// host que el cliente, así que las llamadas son del mismo origen y no hay CORS.
const fachada = process.env.FACHADA_URL ?? "http://127.0.0.1:18090";

export default defineConfig({
  plugins: [react()],
  server: {
    // Es la redirección que ya acepta el realm de la Fase 2 para desarrollo: http://localhost:3000/
    host: "localhost",
    port: 3000,
    strictPort: true,
    proxy: { "/ticketera.v1.": fachada },
  },
  build: { target: "es2022", assetsInlineLimit: 0 },
  test: { environment: "jsdom", include: ["pruebas/**/*.test.{ts,tsx}"], restoreMocks: true },
});
