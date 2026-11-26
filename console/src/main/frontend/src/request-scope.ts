/** A page/credential lifetime. Disposing blocks both late results and follow-up requests. */
export function createRequestScope(api: (path: string, init?: RequestInit) => Promise<unknown>) {
  let active = true;
  const controllers = new Set<AbortController>();
  const assertActive = () => { if (!active) throw new DOMException('Aborted', 'AbortError'); };
  return {
    isActive: () => active,
    ensureActive: assertActive,
    async request(path: string, init: RequestInit = {}): Promise<unknown> {
      assertActive();
      const controller = new AbortController();
      controllers.add(controller);
      try {
        const result = await api(path, { ...init, signal: controller.signal });
        assertActive();
        return result;
      } catch (error) {
        assertActive();
        throw error;
      } finally { controllers.delete(controller); }
    },
    dispose() {
      active = false;
      controllers.forEach(controller => controller.abort());
      controllers.clear();
    },
  };
}
export type RequestScope = ReturnType<typeof createRequestScope>;
