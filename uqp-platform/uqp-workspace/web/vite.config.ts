import { fileURLToPath } from 'node:url';
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig(({ command, mode }) => {
  const excludeMock = command === 'build' && mode !== 'test' && process.env.VITE_MOCK_MODE !== 'true';
  return {
    base: './',
    plugins: [react()],
    resolve: {
      dedupe: ['react', 'react-dom'],
      alias: excludeMock ? [{
        find: /^\.\/mockBackend$/,
        replacement: fileURLToPath(new URL('./src/api/mockBackendDisabled.ts', import.meta.url)),
      }] : [],
    },
    build: {
      outDir: process.env.VITE_OUT_DIR || 'dist',
      emptyOutDir: true,
      rollupOptions: {
        output: {
          manualChunks(id) {
            if (id.includes('node_modules/monaco-editor')) return 'monaco-sql';
            if (id.includes('node_modules/react') || id.includes('node_modules/zustand')) return 'react-vendor';
          },
        },
      },
    },
    server: { port: 5174, strictPort: true, fs: { allow: ['.', '../../uqp-ui'] } },
  };
});
