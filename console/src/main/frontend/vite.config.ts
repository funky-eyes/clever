import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import { resolve } from 'node:path';

export default defineConfig({
  plugins: [react()],
  base: '/console/',
  build: {
    outDir: resolve(import.meta.dirname, '../../../target/frontend-dist'),
    emptyOutDir: true,
    sourcemap: true
  }
});
