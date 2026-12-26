import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig({
  plugins: [react()],
  build: {
    outDir: '../src/main/resources/static',
    emptyOutDir: true,
    rollupOptions: {
      output: {
        manualChunks(id) {
          const norm = id.replace(/\\/g, '/');
          if (
            norm.includes('commonjsHelpers') ||
            norm.includes('/node_modules/react/') ||
            norm.includes('/node_modules/react-dom/') ||
            norm.includes('/node_modules/scheduler/')
          ) {
            return 'vendor-react';
          }
          if (!norm.includes('/node_modules/')) return undefined;
          if (
            norm.includes('/node_modules/@radix-ui/') ||
            norm.includes('/node_modules/@floating-ui/') ||
            norm.includes('/node_modules/aria-hidden/') ||
            norm.includes('/node_modules/react-remove-scroll') ||
            norm.includes('/node_modules/react-style-singleton/') ||
            norm.includes('/node_modules/use-callback-ref/') ||
            norm.includes('/node_modules/use-sidecar/') ||
            norm.includes('/node_modules/get-nonce/') ||
            norm.includes('/node_modules/tslib/')
          ) {
            return 'vendor-radix';
          }
          if (norm.includes('/node_modules/diff/')) {
            return 'vendor-diff';
          }
          if (norm.includes('/node_modules/lucide-react/')) {
            return 'vendor-icons';
          }
          if (
            norm.includes('/node_modules/tailwind-merge/') ||
            norm.includes('/node_modules/clsx/')
          ) {
            return 'vendor-ui';
          }
          return undefined;
        },
      },
    },
  },
  server: {
    proxy: {
      '/api': 'http://127.0.0.1:8080',
      '/mcp': 'http://127.0.0.1:8080',
    },
  },
});
