import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { defineConfig, type Alias } from 'vite';
import react from '@vitejs/plugin-react';

const rootDir = path.dirname(fileURLToPath(import.meta.url));

export default defineConfig(({ command, mode }) => {
  const isConsoleBuild = process.env.VITE_PLANE === 'console';
  const stripMockInProd = command === 'build' && mode !== 'test' && process.env.VITE_MOCK_MODE !== 'true';

  const alias: Alias[] = [];
  if (stripMockInProd) {
    alias.push({
      find: /^\.\/mockBackend$/,
      replacement: path.resolve(rootDir, 'src/api/mockBackendDisabled.ts'),
    });
  }
  if (isConsoleBuild) {
    alias.push({
      find: /^\.\/WorkspaceRouteView$/,
      replacement: path.resolve(rootDir, 'src/WorkspaceRouteViewStub.tsx'),
    });
  }

  return {
    base: process.env.VITE_BASE || './',
    plugins: [react()],
    resolve: { alias },
    build: {
      outDir: process.env.VITE_OUT_DIR || 'dist',
      emptyOutDir: true,
      sourcemap: false,
      rollupOptions: {
        output: {
          manualChunks(id) {
            if (id.includes('node_modules/monaco-editor')) return 'monaco-sql';
            if (id.includes('node_modules/react') || id.includes('node_modules/zustand')) return 'react-vendor';
            return undefined;
          },
        },
      },
    },
    server: {
      port: 5174,
      strictPort: true,
    },
  };
});
